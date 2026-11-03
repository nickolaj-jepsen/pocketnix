//! One stream's threads: a reader that parses the app's frames, and a writer that converts, encodes
//! and sends, so a socket that stalls holds up neither capture nor input.

use anyhow::{Context, Result};
use std::fs::File;
use std::io::Write;
use std::os::fd::{AsRawFd, OwnedFd};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::mpsc::{Receiver, Sender, channel};
use std::sync::{Arc, Mutex};
use std::thread::JoinHandle;
use std::time::{Duration, Instant};

use crate::encoder::{Encoder, PixelOrder};
use crate::proto::{self, Incoming};

/// What wakes the main loop: a message, with an eventfd its poll can see.
#[derive(Clone)]
pub struct Cmds {
    tx: Sender<Cmd>,
    wake: Arc<File>,
}

pub enum Cmd {
    /// A stream the agent handed over, with its Hello's JSON line.
    NewStream(OwnedFd, Vec<u8>),
    Message(u64, Incoming),
    /// The stream of this generation ended or broke.
    Ended(u64),
    /// Nothing but a look at the flow limit and the buffers.
    Look,
}

impl Cmds {
    /// The sender, the receiver, and the descriptor that's readable while anything was sent.
    pub fn new() -> Result<(Self, Receiver<Cmd>, Arc<File>)> {
        // SAFETY: eventfd takes no pointers, and the result is checked.
        let fd = unsafe { libc::eventfd(0, libc::EFD_CLOEXEC | libc::EFD_NONBLOCK) };
        if fd < 0 {
            return Err(std::io::Error::last_os_error()).context("eventfd");
        }
        // SAFETY: just created, and owned from here.
        let wake = Arc::new(unsafe { <File as std::os::fd::FromRawFd>::from_raw_fd(fd) });
        let (tx, rx) = channel();
        Ok((Self { tx, wake: wake.clone() }, rx, wake))
    }

    pub fn send(&self, cmd: Cmd) {
        // The receiver goes only with the process.
        let _ = self.tx.send(cmd);
        let _ = (&*self.wake).write_all(&1u64.to_ne_bytes());
    }
}

/// A shared mapping of a capture buffer.
pub struct Mapping {
    pub ptr: *mut u8,
    pub len: usize,
}

// SAFETY: [Busy] hands the bytes between the compositor, the main loop and the writer, one at a time.
unsafe impl Send for Mapping {}
unsafe impl Sync for Mapping {}

impl Drop for Mapping {
    fn drop(&mut self) {
        // SAFETY: mapped once by the buffer that made this, and unmapped only here.
        unsafe { libc::munmap(self.ptr.cast(), self.len) };
    }
}

/// A capture that's ready to encode, whose buffer stays out of use until `busy` is cleared.
pub struct Captured {
    pub pixels: Arc<Mapping>,
    pub busy: Arc<AtomicBool>,
    pub width: u32,
    pub height: u32,
    pub stride: u32,
    pub order: PixelOrder,
    pub pts: u64,
}

pub enum Item {
    Bytes(Vec<u8>),
    /// An `output` answer: the unit encoded next after it is a keyframe. The writer sets that as it
    /// sends this, or a unit already on its way would take the keyframe and the new size none.
    Output(Vec<u8>),
    Frame(Captured),
    Stop,
}

/// What the threads share with the main loop.
pub struct Shared {
    /// The highest `seq` the app answered.
    pub answered: AtomicU64,
    /// A KEYFRAME or `output` waits for the next unit encoded.
    pub want_idr: AtomicBool,
}

/// The two threads of one stream, and the descriptor they share.
pub struct Stream {
    pub generation: u64,
    file: Arc<File>,
    pub items: Sender<Item>,
    pub shared: Arc<Shared>,
    /// Units handed to the writer, whose `seq`s are 1 up to this.
    pub issued: u64,
    /// The Hello's version until it's answered.
    pub unanswered_hello: Option<(u32, Instant)>,
    /// The size and scale the app was last told.
    pub announced: (u32, u32, f64),
    /// An `output` waiting for its answer.
    pub output_pending: bool,
    reader: Mutex<Option<JoinHandle<()>>>,
    writer: Mutex<Option<JoinHandle<()>>>,
}

impl Stream {
    /// Starts the threads on `fd`. Nothing is sent until the main loop says so.
    pub fn start(generation: u64, fd: OwnedFd, hello_version: u32, max_bitrate: u64, cmds: Cmds) -> Result<Self> {
        // Go's descriptors arrive non-blocking.
        set_blocking(&fd)?;
        let file = Arc::new(File::from(fd));
        let shared = Arc::new(Shared { answered: AtomicU64::new(0), want_idr: AtomicBool::new(true) });
        let (items, rx) = channel();
        let writer = {
            let (file, shared, cmds) = (file.clone(), shared.clone(), cmds.clone());
            std::thread::Builder::new()
                .name("writer".into())
                .spawn(move || write_loop(generation, &file, rx, &shared, max_bitrate, &cmds))?
        };
        let reader = {
            let (file, shared) = (file.clone(), shared.clone());
            std::thread::Builder::new()
                .name("reader".into())
                .spawn(move || read_loop(generation, &file, &shared, &cmds))?
        };
        Ok(Self {
            generation,
            file,
            items,
            shared,
            issued: 0,
            unanswered_hello: Some((hello_version, Instant::now())),
            announced: (0, 0, 0.0),
            output_pending: false,
            reader: Mutex::new(Some(reader)),
            writer: Mutex::new(Some(writer)),
        })
    }

    pub fn send(&self, bytes: Vec<u8>) {
        let _ = self.items.send(Item::Bytes(bytes));
    }

    /// Sends an `output` answer, as [Item::Output].
    pub fn send_output(&self, bytes: Vec<u8>) {
        let _ = self.items.send(Item::Output(bytes));
    }

    /// How many units the app hasn't answered.
    pub fn unanswered(&self) -> u64 {
        self.issued.saturating_sub(self.shared.answered.load(Ordering::Acquire))
    }

    /// Ends the stream at once, whatever is queued.
    pub fn abort(self) {
        self.shutdown();
        let _ = self.items.send(Item::Stop);
        self.join();
    }

    /// Ends the stream after what's queued, unless that stalls.
    pub fn finish(self) {
        let _ = self.items.send(Item::Stop);
        let deadline = Instant::now() + FINISH_WAIT;
        while self.writer.lock().unwrap().as_ref().is_some_and(|w| !w.is_finished()) && Instant::now() < deadline {
            std::thread::sleep(Duration::from_millis(10));
        }
        self.shutdown();
        self.join();
    }

    fn shutdown(&self) {
        // SAFETY: the file is open for as long as self.
        unsafe { libc::shutdown(self.file.as_raw_fd(), libc::SHUT_RDWR) };
    }

    fn join(self) {
        for handle in [self.writer, self.reader] {
            if let Some(h) = handle.into_inner().unwrap() {
                let _ = h.join();
            }
        }
    }
}

const FINISH_WAIT: Duration = Duration::from_secs(2);

fn set_blocking(fd: &OwnedFd) -> Result<()> {
    let fd = fd.as_raw_fd();
    // SAFETY: fcntl with integers, on a descriptor the caller owns.
    let ok = unsafe {
        let flags = libc::fcntl(fd, libc::F_GETFL);
        flags >= 0 && libc::fcntl(fd, libc::F_SETFL, flags & !libc::O_NONBLOCK) == 0
    };
    if !ok {
        return Err(std::io::Error::last_os_error()).context("making the stream blocking");
    }
    Ok(())
}

fn read_loop(generation: u64, mut file: &File, shared: &Shared, cmds: &Cmds) {
    loop {
        let message = proto::read_frame(&mut file).and_then(|f| f.map(|(ty, p)| proto::parse(ty, &p)).transpose());
        match message {
            Ok(None) => break,
            Ok(Some(Incoming::Skipped)) => {}
            Ok(Some(Incoming::Presented(seq))) => {
                shared.answered.fetch_max(seq, Ordering::AcqRel);
                cmds.send(Cmd::Look);
            }
            Ok(Some(message)) => {
                if message == Incoming::Keyframe {
                    shared.want_idr.store(true, Ordering::Release);
                }
                cmds.send(Cmd::Message(generation, message));
            }
            Err(e) => {
                eprintln!("stream {generation}: {e:#}");
                break;
            }
        }
    }
    cmds.send(Cmd::Ended(generation));
}

fn write_loop(generation: u64, mut file: &File, rx: Receiver<Item>, shared: &Shared, max_bitrate: u64, cmds: &Cmds) {
    let mut encoder: Option<Encoder> = None;
    let mut seq = 0;
    let mut broken = false;
    for item in rx {
        let sent = match item {
            Item::Stop => break,
            Item::Bytes(_) | Item::Output(_) | Item::Frame(_) if broken => {
                if let Item::Frame(f) = item {
                    f.busy.store(false, Ordering::Release);
                }
                Ok(())
            }
            Item::Bytes(bytes) => file.write_all(&bytes).map_err(Into::into),
            Item::Output(bytes) => {
                shared.want_idr.store(true, Ordering::Release);
                file.write_all(&bytes).map_err(Into::into)
            }
            Item::Frame(frame) => {
                seq += 1;
                send_frame(&mut file, frame, seq, &mut encoder, shared, max_bitrate, cmds)
            }
        };
        if let Err(e) = sent {
            eprintln!("stream {generation}: {e:#}");
            broken = true;
            cmds.send(Cmd::Ended(generation));
        }
    }
}

fn send_frame(
    w: &mut impl Write,
    frame: Captured,
    seq: u64,
    encoder: &mut Option<Encoder>,
    shared: &Shared,
    max_bitrate: u64,
    cmds: &Cmds,
) -> Result<()> {
    let converted = convert(&frame, encoder, max_bitrate);
    frame.busy.store(false, Ordering::Release);
    cmds.send(Cmd::Look);
    let enc = converted?;
    let idr = shared.want_idr.swap(false, Ordering::AcqRel);
    let (unit, keyframe) = enc.encode(idr)?;
    proto::write_unit(w, seq, frame.pts, keyframe, unit)
}

/// Converts into an encoder of the frame's size. A new encoder starts with an IDR by itself.
fn convert<'a>(frame: &Captured, encoder: &'a mut Option<Encoder>, max_bitrate: u64) -> Result<&'a mut Encoder> {
    if encoder.as_ref().is_none_or(|e| (e.width, e.height) != (frame.width, frame.height)) {
        *encoder = Some(Encoder::new(frame.width, frame.height, max_bitrate)?);
    }
    let enc = encoder.as_mut().expect("just set");
    enc.convert(frame.pixels.ptr, frame.stride, frame.order)?;
    Ok(enc)
}
