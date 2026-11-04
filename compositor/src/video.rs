//! Per-window video's compositor side (docs/gui-protocol.md "Video commits"): which surfaces are
//! busy enough for it, and their encoders.
//!
//! The encoder is behind [VideoEncoder] because x264 is GPL and this crate isn't: the one
//! implementation here runs a separate program ([ProcessEncoders]), so this binary links no
//! encoder at all. See `compositor/AGENTS.md`.

use std::collections::VecDeque;
use std::io::Read;
use std::io::Write;
use std::os::fd::AsRawFd;
use std::os::fd::FromRawFd;
use std::os::fd::OwnedFd;
use std::os::unix::net::UnixStream;
use std::path::PathBuf;
use std::process::Child;
use std::process::Command;
use std::process::Stdio;
use std::sync::Arc;
use std::sync::Mutex;
use std::sync::atomic::AtomicBool;
use std::sync::atomic::AtomicU64;
use std::sync::atomic::AtomicUsize;
use std::sync::atomic::Ordering;
use std::sync::mpsc;
use std::time::Duration;
use std::time::Instant;

use anyhow::Context;
use anyhow::Result;
use anyhow::bail;
use smithay::reexports::calloop::ping::Ping;
use tracing::warn;

use crate::protocol;
use crate::protocol::Commit;

/// Pictures a surface's encoder can hold, the one it's on included. Past this its window waits, so
/// a client outrunning the encoder skips frames instead of queueing them.
const SLOTS: usize = 2;

/// How long an encoder may take over a picture before it counts as hung. It's on the connection's
/// path: the writer waits for each unit in stream order.
const ENCODE_TIMEOUT: Duration = Duration::from_secs(2);

/// How often a connection with a surface in video looks for one gone idle, as an idle client
/// wakes nothing.
pub const IDLE_CHECK: Duration = Duration::from_millis(250);

/// Below this many pixels the pixel path costs too little to beat.
const MIN_AREA: u64 = 256 * 256;

/// Above this, x264's single thread wouldn't keep up on the phone at any useful rate.
const MAX_AREA: u64 = 3840 * 2160;

/// The time [Busy] looks back over to enter video, and the changes and damage it wants in it:
/// 15 per second, for a video at its usual rates but not a blinking cursor.
const ENTER_OVER: Duration = Duration::from_millis(500);
const ENTER_CHANGES: usize = 8;
const ENTER_DAMAGE: f32 = 0.3;

/// The same for staying in video, longer and lower so that a surface doesn't flap.
const STAY_OVER: Duration = Duration::from_secs(1);
const STAY_CHANGES: usize = 5;
const STAY_DAMAGE: f32 = 0.1;

/// How a surface has been drawing lately, as one emitter saw it: each content change it took, with
/// the fraction of the buffer that changed. A scroll counts only its new rows, as the pixel path
/// already sends it cheaply.
#[derive(Default)]
pub struct Busy {
    changes: VecDeque<(Instant, f32)>,
}

impl Busy {
    pub fn saw(&mut self, now: Instant, damage: f32) {
        while self.changes.front().is_some_and(|(t, _)| now.duration_since(*t) > STAY_OVER) {
            self.changes.pop_front();
        }
        self.changes.push_back((now, damage));
    }

    /// Forgets what it saw, so a surface shows it's busy all over again.
    pub fn reset(&mut self) {
        self.changes.clear();
    }

    fn holds(&self, now: Instant, over: Duration, changes: usize, damage: f32) -> bool {
        let recent = self.changes.iter().filter(|(t, _)| now.duration_since(*t) <= over);
        let (n, sum) = recent.fold((0, 0.0), |(n, sum), (_, d)| (n + 1, sum + d));
        n >= changes && sum / n as f32 >= damage
    }

    pub fn should_enter(&self, now: Instant) -> bool {
        self.holds(now, ENTER_OVER, ENTER_CHANGES, ENTER_DAMAGE)
    }

    pub fn should_stay(&self, now: Instant) -> bool {
        self.holds(now, STAY_OVER, STAY_CHANGES, STAY_DAMAGE)
    }
}

/// Whether a buffer's size is one video is worth it for.
pub fn worth_encoding(width: u32, height: u32) -> bool {
    (MIN_AREA..=MAX_AREA).contains(&(width as u64 * height as u64))
}

/// A surface's pictures on their way to its encoder: slots of whole buffers in shared memory, so a
/// picture is copied once, on the event loop, whichever encoder reads it. A slot belongs to the
/// event loop while free, and to the worker from [Pending::submit] until it's freed again.
pub struct Pictures {
    fd: OwnedFd,
    map: *mut u8,
    slot_size: usize,
}

// SAFETY: the slots' ownership, above, keeps writers apart from readers.
unsafe impl Send for Pictures {}
// SAFETY: as Send.
unsafe impl Sync for Pictures {}

impl Pictures {
    fn new(slot_size: usize) -> Result<Self> {
        // SAFETY: memfd_create with a valid C string; the descriptor is checked and owned at once,
        // and sized before it's mapped.
        unsafe {
            let fd = libc::memfd_create(c"pocketnix-video".as_ptr(), libc::MFD_CLOEXEC);
            if fd < 0 {
                return Err(std::io::Error::last_os_error()).context("memfd_create");
            }
            let fd = OwnedFd::from_raw_fd(fd);
            let len = slot_size * SLOTS;
            if libc::ftruncate(fd.as_raw_fd(), len as libc::off_t) != 0 {
                return Err(std::io::Error::last_os_error()).context("sizing the pictures");
            }
            let map = libc::mmap(std::ptr::null_mut(), len, libc::PROT_READ | libc::PROT_WRITE, libc::MAP_SHARED, fd.as_raw_fd(), 0);
            if map == libc::MAP_FAILED {
                return Err(std::io::Error::last_os_error()).context("mapping the pictures");
            }
            Ok(Self { fd, map: map.cast(), slot_size })
        }
    }

    /// A slot's picture: rows of R, G, B, x, tightly packed. The caller owns the slot.
    pub fn slot(&self, slot: usize) -> &[u8] {
        assert!(slot < SLOTS);
        // SAFETY: in the mapping, which lives as long as self.
        unsafe { std::slice::from_raw_parts(self.map.add(slot * self.slot_size), self.slot_size) }
    }

    fn fill(&self, slot: usize, rgba: &[u8]) {
        assert!(slot < SLOTS && rgba.len() == self.slot_size);
        // SAFETY: in the mapping, and the event loop owns a slot it's taken from the free list.
        unsafe { std::ptr::copy_nonoverlapping(rgba.as_ptr(), self.map.add(slot * self.slot_size), self.slot_size) }
    }
}

impl Drop for Pictures {
    fn drop(&mut self) {
        // SAFETY: mapped in new with this length.
        unsafe { libc::munmap(self.map.cast(), self.slot_size * SLOTS) };
    }
}

/// One surface's H.264 encoder, used from its worker thread. Its output keeps to "The commit" and
/// "Checking a unit" in docs/gui-protocol.md, for pictures of the size it was opened with.
pub trait VideoEncoder: Send {
    /// One access unit for the picture in `slot`; an IDR with its SPS and PPS if `idr`.
    fn encode(&mut self, pictures: &Pictures, slot: usize, idr: bool) -> Result<Vec<u8>>;
}

/// What makes a connection's encoders. Opening may block, as it runs on a worker.
pub trait EncoderFactory: Send + Sync {
    fn open(&self, width: u32, height: u32, pictures: &Pictures) -> Result<Box<dyn VideoEncoder>>;
}

/// Encoders in processes of their own, `video/src/encoder_main.rs`'s protocol.
pub struct ProcessEncoders {
    pub program: PathBuf,
}

impl EncoderFactory for ProcessEncoders {
    fn open(&self, width: u32, height: u32, pictures: &Pictures) -> Result<Box<dyn VideoEncoder>> {
        let (socket, theirs) = UnixStream::pair()?;
        socket.set_read_timeout(Some(ENCODE_TIMEOUT))?;
        socket.set_write_timeout(Some(ENCODE_TIMEOUT))?;
        let child = Command::new(&self.program)
            .args([width.to_string(), height.to_string(), SLOTS.to_string()])
            .stdin(Stdio::from(OwnedFd::from(theirs)))
            .stdout(Stdio::from(pictures.fd.try_clone()?))
            .env_remove("LD_LIBRARY_PATH")
            .spawn()
            .with_context(|| format!("starting {}", self.program.display()))?;
        Ok(Box::new(ProcessEncoder { child, socket }))
    }
}

struct ProcessEncoder {
    child: Child,
    socket: UnixStream,
}

impl VideoEncoder for ProcessEncoder {
    fn encode(&mut self, _pictures: &Pictures, slot: usize, idr: bool) -> Result<Vec<u8>> {
        self.socket.write_all(&[slot as u8, idr as u8])?;
        let mut len = [0u8; 4];
        self.socket.read_exact(&mut len)?;
        let len = u32::from_le_bytes(len) as usize;
        if len > protocol::MAX_VIDEO_COMMIT {
            bail!("an access unit of {len} bytes");
        }
        let mut unit = vec![0; len];
        self.socket.read_exact(&mut unit)?;
        Ok(unit)
    }
}

impl Drop for ProcessEncoder {
    fn drop(&mut self) {
        let _ = self.child.kill();
        let _ = self.child.wait();
    }
}

/// What a connection's workers share with its emitter and writer.
pub struct Shared {
    /// The writer's queued bytes: a unit counts from when it's encoded.
    pub queued: Arc<AtomicUsize>,
    /// An emitter holding a window back for an encoder wants the event loop woken.
    pub waiting: AtomicBool,
    pub wake: Ping,
    /// Taken into the stats at each flush.
    pub encode_ns: AtomicU64,
    pub bytes: AtomicU64,
    pub failures: AtomicU64,
}

/// A commit's frames, coming from its encoder's worker. It takes the commit's place in the
/// writer's queue, which is what keeps a slower encoder in stream order.
pub type Unit = mpsc::Receiver<Vec<Vec<u8>>>;

struct Job {
    commit: Commit,
    slot: usize,
    idr: bool,
    reply: mpsc::Sender<Vec<Vec<u8>>>,
}

/// A surface in video: its encoder's worker and the pictures on their way to it.
pub struct Track {
    pub width: u32,
    pub height: u32,
    pictures: Arc<Pictures>,
    free: Arc<Mutex<Vec<usize>>>,
    jobs: mpsc::Sender<Job>,
    failed: Arc<AtomicBool>,
    last_unit: Arc<AtomicUsize>,
}

impl Track {
    /// Starts the worker of a new encoder for `width` × `height`. The encoder opens there, and one
    /// that doesn't shows as [Self::failed].
    pub fn start(encoders: Arc<dyn EncoderFactory>, width: u32, height: u32, shared: Arc<Shared>) -> Result<Self> {
        let pictures = Arc::new(Pictures::new(width as usize * height as usize * 4)?);
        let free = Arc::new(Mutex::new((0..SLOTS).collect::<Vec<_>>()));
        let failed = Arc::new(AtomicBool::new(false));
        let last_unit = Arc::new(AtomicUsize::new(0));
        let (jobs, rx) = mpsc::channel();
        let worker = Worker {
            pictures: pictures.clone(),
            free: free.clone(),
            failed: failed.clone(),
            last_unit: last_unit.clone(),
            shared,
        };
        std::thread::Builder::new().name("video-encoder".into()).spawn(move || {
            let encoder = encoders.open(width, height, &worker.pictures);
            worker.run(encoder, rx);
        })?;
        Ok(Self { width, height, pictures, free, jobs, failed, last_unit })
    }

    /// Whether the event loop can give it a picture.
    pub fn has_room(&self) -> bool {
        !self.free.lock().unwrap().is_empty()
    }

    /// Whether its encoder failed: what it hasn't encoded goes as FULL pixels, whatever the commit
    /// was built as, so the stream stays right until the emitter has seen this.
    pub fn failed(&self) -> bool {
        self.failed.load(Ordering::Acquire)
    }

    /// Takes a copy of `rgba` for a commit that's yet to get its seq, if there's room.
    pub fn take_picture(&self, rgba: &[u8], idr: bool) -> Option<Pending> {
        let slot = self.free.lock().unwrap().pop()?;
        self.pictures.fill(slot, rgba);
        Some(Pending { slot, idr, jobs: self.jobs.clone(), last_unit: self.last_unit.clone() })
    }
}

/// A picture copied, waiting for its commit's seq.
pub struct Pending {
    slot: usize,
    idr: bool,
    jobs: mpsc::Sender<Job>,
    last_unit: Arc<AtomicUsize>,
}

impl Pending {
    /// What the commit is likely to cost on the wire, for pacing: its encoder's last unit.
    pub fn bytes_estimate(&self) -> usize {
        self.last_unit.load(Ordering::Relaxed)
    }

    /// Hands the picture and its commit, seq and flags final, to the worker.
    pub fn submit(self, commit: Commit) -> Unit {
        let (reply, unit) = mpsc::channel();
        // A worker gone drops `reply`, which the writer takes for a broken connection.
        let _ = self.jobs.send(Job { commit, slot: self.slot, idr: self.idr, reply });
        unit
    }
}

struct Worker {
    pictures: Arc<Pictures>,
    free: Arc<Mutex<Vec<usize>>>,
    failed: Arc<AtomicBool>,
    last_unit: Arc<AtomicUsize>,
    shared: Arc<Shared>,
}

impl Worker {
    fn run(&self, encoder: Result<Box<dyn VideoEncoder>>, jobs: mpsc::Receiver<Job>) {
        let mut encoder = match encoder {
            Ok(encoder) => Some(encoder),
            Err(e) => {
                self.fail(&e);
                None
            }
        };
        for job in jobs {
            let frames = self.frames(&mut encoder, &job);
            let bytes: usize = frames.iter().map(Vec::len).sum();
            self.shared.queued.fetch_add(bytes, Ordering::AcqRel);
            self.shared.bytes.fetch_add(bytes as u64, Ordering::Relaxed);
            let _ = job.reply.send(frames);
            self.free.lock().unwrap().push(job.slot);
            if self.shared.waiting.swap(false, Ordering::SeqCst) {
                self.shared.wake.ping();
            }
        }
    }

    fn fail(&self, why: &anyhow::Error) {
        warn!("video encoder: {why:#}");
        self.failed.store(true, Ordering::Release);
        self.shared.failures.fetch_add(1, Ordering::Relaxed);
        // The surface goes on to pixels only at a flush, and the client may be idle.
        self.shared.wake.ping();
    }

    fn frames(&self, encoder: &mut Option<Box<dyn VideoEncoder>>, job: &Job) -> Vec<Vec<u8>> {
        let mut commit = job.commit.clone();
        if let Some(e) = encoder {
            let start = Instant::now();
            let unit = e.encode(&self.pictures, job.slot, job.idr).and_then(|unit| {
                if unit.is_empty() || unit.len() > protocol::MAX_VIDEO_COMMIT {
                    bail!("an access unit of {} bytes", unit.len());
                }
                Ok(unit)
            });
            match unit {
                Ok(unit) => {
                    self.shared.encode_ns.fetch_add(start.elapsed().as_nanos() as u64, Ordering::Relaxed);
                    self.last_unit.store(unit.len(), Ordering::Relaxed);
                    return commit.encode(&unit);
                }
                Err(why) => {
                    self.fail(&why);
                    *encoder = None;
                }
            }
        }
        // The same place in the stream, as a commit that needs nothing before it.
        commit.flags |= protocol::FLAG_FULL;
        let pixels = self.pictures.slot(job.slot);
        match protocol::compress(pixels, &mut Vec::new()) {
            Some(packed) => {
                commit.encoding = protocol::ENCODING_ZSTD;
                commit.encode(&packed)
            }
            None => {
                commit.encoding = protocol::ENCODING_RAW;
                commit.encode(pixels)
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// `Busy` after `n` changes of `damage` at `rate` per second, ending at the time it returns.
    fn drawn(busy: &mut Busy, n: u32, rate: u32, damage: f32, start: Instant) -> Instant {
        let mut now = start;
        for _ in 0..n {
            now += Duration::from_secs(1) / rate;
            busy.saw(now, damage);
        }
        now
    }

    #[test]
    fn a_surface_redrawn_whole_at_video_rates_is_busy() {
        let mut busy = Busy::default();
        let now = drawn(&mut busy, 30, 30, 1.0, Instant::now());
        assert!(busy.should_enter(now));
    }

    #[test]
    fn slow_or_small_changes_are_not_busy() {
        let (mut slow, mut small) = (Busy::default(), Busy::default());
        let start = Instant::now();
        let slow_ended = drawn(&mut slow, 10, 5, 1.0, start);
        let small_ended = drawn(&mut small, 60, 60, 0.01, start);
        assert!(!slow.should_enter(slow_ended));
        assert!(!small.should_enter(small_ended));
    }

    #[test]
    fn a_busy_surface_gone_idle_stops_being_busy_with_no_more_changes() {
        let mut busy = Busy::default();
        let now = drawn(&mut busy, 60, 60, 1.0, Instant::now());
        assert!(busy.should_stay(now));
        assert!(!busy.should_stay(now + STAY_OVER + Duration::from_millis(1)));
    }

    #[test]
    fn staying_asks_less_than_entering() {
        let mut busy = Busy::default();
        let now = drawn(&mut busy, 10, 10, 0.2, Instant::now());
        assert!(!busy.should_enter(now));
        assert!(busy.should_stay(now));
    }

    #[test]
    fn a_reset_makes_it_prove_itself_again() {
        let mut busy = Busy::default();
        let now = drawn(&mut busy, 60, 60, 1.0, Instant::now());
        busy.reset();
        assert!(!busy.should_enter(now));
    }

    #[test]
    fn size_decides_whether_its_worth_it() {
        assert!(!worth_encoding(64, 64));
        assert!(worth_encoding(1280, 720));
        assert!(!worth_encoding(8000, 8000));
    }
}
