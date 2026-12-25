//! An emitter turns the scene into something a consumer shows, and paces the
//! windows it shows. One lives per connection: a new one holds nothing, so
//! its first flush is whole.
//!
//! [GuiEmitter] speaks the GUI protocol: window metadata, surface membership
//! and one group of commits per changed window, after each dispatch. A second
//! emitter's counters go under a prefix of its own (`video.*`): the unprefixed
//! ones are this one's, and `pocketnix bench report` reads them.

use std::collections::HashMap;
use std::collections::HashSet;
use std::io::BufWriter;
use std::io::Write;
use std::os::unix::net::UnixStream;
use std::path::Path;
use std::sync::Arc;
use std::sync::atomic::AtomicBool;
use std::sync::atomic::AtomicU64;
use std::sync::atomic::AtomicUsize;
use std::sync::atomic::Ordering;
use std::sync::mpsc;
use std::time::Instant;

use anyhow::Result;
use serde_json::Value;
use serde_json::json;
use smithay::reexports::calloop::ping::Ping;
use smithay::reexports::wayland_server::protocol::wl_callback::WlCallback;
use smithay::wayland::compositor;

use crate::commit::Built;
use crate::commit::SurfaceWire;
use crate::commit::VideoOffer;
use crate::commit::build_commit;
use crate::commit::toplevel_json;
use crate::guestram::Frames;
pub use crate::pacer::ANIMATION_RATE;
pub use crate::pacer::Limit;
use crate::pacer::Pacer;
use crate::protocol;
use crate::scene::Layer;
use crate::scene::SceneView;
use crate::scene::WindowView;
use crate::stats::Stats;
use crate::surface::with_surf;
use crate::video;
use crate::video::EncoderFactory;
use crate::video::Unit;

/// Above this many queued bytes the compositor stops sending content until
/// the writer catches up; below half of it, it resumes.
const BACKLOG: usize = 16 << 20;

/// A consumer of the scene.
pub trait Emitter {
    /// Whether it's too far behind to take content. A backlogged emitter is
    /// not flushed, so the scene's changes pile up in the surfaces' logs for
    /// it, however long that lasts. It wakes the event loop once it can take
    /// more.
    fn backlogged(&self) -> bool;

    /// Brings the consumer up to date with `scene`, as far as it needs to be.
    /// An emitter that shows a window takes its surfaces' frame callbacks,
    /// and fires them at the pace its consumer shows them.
    fn flush(&mut self, scene: &mut SceneView<'_>, stats: &mut Stats);
}

/// What goes down the connection, in order.
enum Out {
    Frame(Vec<u8>),
    Unit(Unit),
}

/// The GUI protocol's outbound half of one connection.
pub struct GuiEmitter {
    tx: mpsc::Sender<Out>,
    queued: Arc<AtomicUsize>,
    discard: Arc<AtomicBool>,
    starved: Arc<AtomicBool>,
    /// The app asked for a content hash on every commit that carries pixels.
    hashes: bool,
    /// Commits' hashes go to the log too (`--log-hashes`).
    log_hashes: bool,
    /// The app maps guest RAM: big data may go as PAGES.
    guest_ram: bool,
    frames: Frames,
    seq: u32,
    /// The last `toplevel` message sent per toplevel id, with its window.
    pub toplevels: HashMap<u32, (u32, Value)>,
    /// The surfaces announced per window id, with their toplevel's id.
    surfaces: HashMap<u32, Vec<(u32, u32)>>,
    wire: HashMap<u32, SurfaceWire>,
    /// The last `apps` message sent.
    pub apps: Option<Value>,
    pacer: Pacer,
    video: VideoOffer,
}

impl GuiEmitter {
    /// Starts the writer thread for `stream`. `wake` pings the event loop
    /// when a backlogged emitter can take more; `guest_socket` is where
    /// frame buffers come from; `encoders`, if any, make video possible.
    pub fn new(
        stream: UnixStream,
        guest_socket: Arc<Path>,
        frames_in_flight: usize,
        log_hashes: bool,
        wake: Ping,
        encoders: Option<Arc<dyn EncoderFactory>>,
    ) -> Result<Self> {
        let (tx, rx) = mpsc::channel();
        let queued = Arc::new(AtomicUsize::new(0));
        let discard = Arc::new(AtomicBool::new(false));
        let starved = Arc::new(AtomicBool::new(false));
        let shared = Arc::new(video::Shared {
            queued: queued.clone(),
            waiting: AtomicBool::new(false),
            wake: wake.clone(),
            encode_ns: AtomicU64::new(0),
            bytes: AtomicU64::new(0),
            failures: AtomicU64::new(0),
        });
        {
            let (queued, discard, starved) = (queued.clone(), discard.clone(), starved.clone());
            std::thread::Builder::new()
                .name("gui-writer".into())
                .spawn(move || writer(stream, rx, queued, discard, starved, wake))?;
        }
        Ok(Self {
            tx,
            queued,
            discard,
            starved,
            hashes: false,
            log_hashes,
            guest_ram: false,
            frames: Frames::new(guest_socket, frames_in_flight),
            seq: 0,
            toplevels: HashMap::new(),
            surfaces: HashMap::new(),
            wire: HashMap::new(),
            apps: None,
            pacer: Pacer::new(frames_in_flight),
            video: VideoOffer { encoders, surfaces: 0, pixels_only: HashSet::new(), failed: HashSet::new(), shared },
        })
    }

    /// What the app's hello asked of this connection. `video_surfaces` is how
    /// many surfaces it decodes at once, 0 if none or in no codec we know.
    pub fn configure(&mut self, hashes: bool, guest_ram: bool, video_surfaces: usize) {
        self.hashes = hashes;
        self.guest_ram = guest_ram;
        // A hash can't cover a lossy picture.
        self.video.surfaces = if hashes { 0 } else { video_surfaces };
    }

    pub fn send(&self, frame: Vec<u8>) {
        self.queued.fetch_add(frame.len(), Ordering::AcqRel);
        self.put(Out::Frame(frame));
    }

    fn put(&self, out: Out) {
        if self.tx.send(out).is_err() {
            self.discard.store(true, Ordering::Release);
        }
    }

    /// `video-keyframe`: a surface in video's next BUFFER commit is FULL, and comes now.
    pub fn video_keyframe(&mut self, surface: u32) {
        if let Some(wire) = self.wire.get_mut(&surface).filter(|w| w.video.is_some()) {
            wire.keyframe = true;
        }
    }

    /// `video-pixels`: no more VIDEO for this surface, which if in video leaves at the next flush.
    pub fn video_pixels(&mut self, surface: u32) {
        if self.wire.contains_key(&surface) {
            self.video.pixels_only.insert(surface);
        }
    }

    /// `video-resume`: VIDEO is allowed again. It makes no commit.
    pub fn video_resume(&mut self, surface: u32) {
        self.video.pixels_only.remove(&surface);
    }

    /// Whether a surface is in video, which an idle client wouldn't get out of without a flush.
    pub fn has_video(&self) -> bool {
        self.wire.values().any(|w| w.video.is_some())
    }

    /// What the workers did since the last call.
    fn take_video_stats(&self, stats: &mut Stats) {
        let shared = &self.video.shared;
        stats.add("bytesSent", shared.bytes.swap(0, Ordering::Relaxed));
        stats.add("videoEncodeNs", shared.encode_ns.swap(0, Ordering::Relaxed));
        stats.add("videoFailures", shared.failures.swap(0, Ordering::Relaxed));
    }

    /// Whether a surface of these layers has a picture for an encoder with no room. Such a window
    /// waits whole, so its group stays one, and the encoder's worker wakes the event loop.
    fn encoder_full(&self, layers: &[Layer]) -> bool {
        let full = || {
            layers.iter().any(|l| {
                let track = self.wire.get(&l.id).and_then(|w| w.video.as_ref());
                track.is_some_and(|t| !t.has_room() && !t.failed())
            })
        };
        if !full() {
            return false;
        }
        // Asked before looking again: a slot freed before this gets seen, and one after it wakes.
        self.video.shared.waiting.store(true, Ordering::SeqCst);
        full()
    }

    /// Drops whatever is still queued; nothing more gets written.
    pub fn discard(&self) {
        self.discard.store(true, Ordering::Release);
    }

    /// Stops taking frames; the writer sends what's queued, unless discarded,
    /// and exits. Returns the frame callbacks still waiting on this consumer.
    pub fn finish(self) -> impl Iterator<Item = (u32, Vec<WlCallback>)> {
        self.pacer.into_held()
    }

    /// The app showed `window`'s groups up to `seq`.
    pub fn presented(&mut self, window: u32, seq: u32, time: u32, stats: &mut Stats) {
        stats.presented(window, seq);
        self.pacer.presented(window, seq, time, stats);
    }

    /// The app reported input to `window`, or changed its Android window.
    pub fn touched(&mut self, window: u32, time: u32, stats: &mut Stats) {
        // The id is the app's word: one no window has would stay for good.
        if self.toplevels.contains_key(&window) {
            self.pacer.touched(window, time, stats);
        }
    }

    /// Fires the frame callbacks whose time has come under `limit`, and
    /// returns when the next are due.
    pub fn pace(&mut self, limit: Option<Limit>, time: u32, stats: &mut Stats) -> Option<Instant> {
        self.pacer.tick(limit, time, stats)
    }

    /// The app has copied commit `seq`'s pages.
    pub fn released(&mut self, seq: u32) {
        self.frames.release(seq);
    }

    fn next_seq(&mut self) -> u32 {
        self.seq = self.seq.wrapping_add(1);
        self.seq
    }

    /// Tells the app about toplevels it knows that went away or now draw
    /// in another window. A window's removal takes its dialogs with it.
    fn emit_removals(&mut self, scene: &SceneView<'_>) {
        let mut gone_windows = Vec::new();
        let windows: Vec<u32> = self.toplevels.iter().filter(|(id, (w, _))| *id == w).map(|(id, _)| *id).collect();
        for window in windows {
            if scene.window_of(window) != Some(window) {
                self.toplevels.retain(|_, (w, _)| *w != window);
                for (id, _) in self.surfaces.remove(&window).unwrap_or_default() {
                    self.wire.remove(&id);
                }
                self.send(protocol::json_frame(&json!({"type": "toplevel-removed", "id": window})));
                gone_windows.push(window);
            }
        }
        let dialogs: Vec<(u32, u32)> = self.toplevels.iter().map(|(id, (w, _))| (*id, *w)).filter(|(id, w)| id != w).collect();
        for (dialog, window) in dialogs {
            if scene.window_of(dialog) != Some(window) {
                self.toplevels.remove(&dialog);
                if let Some(surfaces) = self.surfaces.get_mut(&window) {
                    surfaces.retain(|(id, t)| {
                        if *t == dialog {
                            self.wire.remove(id);
                        }
                        *t != dialog
                    });
                }
                self.send(protocol::json_frame(&json!({"type": "toplevel-removed", "id": dialog})));
            }
        }
        let time = scene.time_ms();
        for window in gone_windows {
            self.pacer.window_gone(window, time);
        }
    }

    fn emit_window(&mut self, window: &WindowView, scene: &mut SceneView<'_>, stats: &mut Stats) {
        let start = std::time::Instant::now();
        let Some(layers) = scene.layouts.get(&window.id) else { return };
        let want_hash = self.hashes;

        for toplevel in &window.toplevels {
            let info = toplevel_json(window, toplevel);
            let id = toplevel.id;
            if self.toplevels.get(&id).map(|(w, v)| (*w, v)) != Some((window.id, &info)) {
                self.send(protocol::json_frame(&info));
                let announced = self.toplevels.insert(id, (window.id, info)).is_none();
                if let Some(meta) = scene.meta.get_mut(&id).filter(|_| announced) {
                    for request in meta.early.drain(..).filter(|_| id == window.id) {
                        self.send(protocol::json_frame(&json!({"type": "toplevel-request", "id": id, "request": request})));
                    }
                }
            }
        }
        let ids: Vec<(u32, u32)> = layers.iter().map(|l| (l.id, l.toplevel)).collect();
        let announced = self.surfaces.remove(&window.id).unwrap_or_default();
        for (id, _) in announced.iter().filter(|(id, _)| !ids.iter().any(|(i, _)| i == id)) {
            self.send(protocol::json_frame(&json!({"type": "surface-removed", "id": id})));
            self.wire.remove(id);
        }
        for layer in layers.iter().filter(|l| !announced.iter().any(|(id, _)| *id == l.id)) {
            self.wire.remove(&layer.id);
            self.send(protocol::json_frame(&json!({
                "type": "surface",
                "id": layer.id,
                "window": window.id,
                "toplevel": layer.toplevel,
                "role": layer.role,
                "parent": layer.parent,
            })));
        }
        self.surfaces.insert(window.id, ids);

        // A hidden window's surfaces leave video, which takes no room.
        if window.visible && self.encoder_full(layers) {
            stats.add("videoWaits", 1);
            return;
        }

        let mut group: Vec<Built> = Vec::new();
        let mut callbacks: Vec<WlCallback> = Vec::new();
        let mut frames = self.guest_ram.then_some(&mut self.frames);
        let hash = want_hash || self.log_hashes;
        let mut in_video = self.wire.values().filter(|w| w.video.is_some()).count();
        for (z, layer) in layers.iter().enumerate() {
            let wire = self.wire.entry(layer.id).or_default();
            let built = compositor::with_states(&layer.surface, |d| {
                with_surf(d, |s| {
                    let mut mine = std::mem::take(&mut s.callbacks);
                    let built = build_commit(
                        s,
                        wire,
                        layer,
                        window,
                        z as u16,
                        hash,
                        !mine.is_empty(),
                        frames.as_deref_mut(),
                        &mut self.video,
                        &mut in_video,
                        stats,
                    );
                    callbacks.append(&mut mine);
                    built
                })
                .flatten()
            });
            if let Some(mut built) = built {
                if !want_hash {
                    built.commit.flags &= !protocol::FLAG_HASH;
                    built.commit.hash = 0;
                }
                group.push(built);
            }
        }
        if group.is_empty() {
            debug_assert!(callbacks.is_empty());
            return;
        }
        let last = group.len() - 1;
        let mut seq = 0;
        let mut sent = 0;
        let mut encoding = 0;
        for (i, Built { mut commit, data, hash, loan, picture }) in group.into_iter().enumerate() {
            seq = self.next_seq();
            commit.seq = seq;
            if let Some(loan) = loan {
                self.frames.lend(loan, seq);
            }
            if i < last {
                commit.flags |= protocol::FLAG_GROUPED;
            }
            if self.log_hashes && let Some(hash) = hash {
                eprintln!(
                    "hash surface={} seq={} {}x{} {:016x}",
                    commit.surface, seq, commit.width, commit.height, hash
                );
            }
            if let Some(picture) = picture {
                encoding += picture.bytes_estimate();
                self.put(Out::Unit(picture.submit(commit)));
                continue;
            }
            for frame in commit.encode(&data) {
                sent += frame.len();
                self.send(frame);
            }
        }
        stats.add("bytesSent", sent as u64);
        stats.add("groupsSent", 1);
        stats.sent(window.id, seq);
        stats.record("groupBuild", start.elapsed());
        self.pacer.group_sent(window, seq, sent + encoding, callbacks, scene.time_ms(), stats);
    }
}

impl Emitter for GuiEmitter {
    fn backlogged(&self) -> bool {
        if self.queued.load(Ordering::Acquire) < BACKLOG {
            return false;
        }
        self.starved.store(true, Ordering::Release);
        true
    }

    fn flush(&mut self, scene: &mut SceneView<'_>, stats: &mut Stats) {
        self.take_video_stats(stats);
        self.emit_removals(scene);
        let windows = scene.windows;
        for window in windows {
            self.emit_window(window, scene, stats);
        }
    }
}

fn writer(
    stream: UnixStream,
    rx: mpsc::Receiver<Out>,
    queued: Arc<AtomicUsize>,
    discard: Arc<AtomicBool>,
    starved: Arc<AtomicBool>,
    wake: Ping,
) {
    let mut out = BufWriter::with_capacity(1 << 16, stream);
    let write = |out: &mut BufWriter<UnixStream>, frame: &[u8]| {
        if discard.load(Ordering::Acquire) || out.write_all(frame).is_err() {
            return false;
        }
        let left = queued.fetch_sub(frame.len(), Ordering::AcqRel) - frame.len();
        if left < BACKLOG / 2 && starved.swap(false, Ordering::AcqRel) {
            wake.ping();
        }
        true
    };
    while let Ok(mut next) = rx.recv() {
        let wrote = loop {
            let wrote = match &next {
                Out::Frame(frame) => write(&mut out, frame),
                // What's ahead of a unit doesn't wait for its encoder.
                Out::Unit(unit) => out.flush().is_ok() && unit.recv().is_ok_and(|frames| frames.iter().all(|f| write(&mut out, f))),
            };
            if !wrote {
                break false;
            }
            match rx.try_recv() {
                Ok(item) => next = item,
                Err(_) => break true,
            }
        };
        if !wrote || out.flush().is_err() {
            discard.store(true, Ordering::Release);
            let _ = out.get_ref().shutdown(std::net::Shutdown::Both);
            return;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn nothing_passes_a_unit_its_encoder_is_still_on() {
        use std::io::Read;

        let (ours, theirs) = UnixStream::pair().unwrap();
        ours.set_read_timeout(Some(std::time::Duration::from_secs(10))).unwrap();
        let (wake, _ping) = smithay::reexports::calloop::ping::make_ping().unwrap();
        let (tx, rx) = mpsc::channel();
        let queued = Arc::new(AtomicUsize::new(0));
        let thread = {
            let queued = queued.clone();
            let flags = (Arc::new(AtomicBool::new(false)), Arc::new(AtomicBool::new(false)));
            std::thread::spawn(move || writer(theirs, rx, queued, flags.0, flags.1, wake))
        };
        let (encoded, unit) = mpsc::channel();
        queued.fetch_add(b"beforeremoved".len(), Ordering::AcqRel);
        tx.send(Out::Frame(b"before".to_vec())).unwrap();
        tx.send(Out::Unit(unit)).unwrap();
        tx.send(Out::Frame(b"removed".to_vec())).unwrap();

        // What's ahead of the unit gets out while its encoder works, and nothing behind it does.
        let mut got = [0; 6];
        (&ours).read_exact(&mut got).unwrap();
        assert_eq!(&got, b"before");
        ours.set_nonblocking(true).unwrap();
        std::thread::sleep(std::time::Duration::from_millis(50));
        assert_eq!((&ours).read(&mut [0; 1]).map_err(|e| e.kind()), Err(std::io::ErrorKind::WouldBlock));
        ours.set_nonblocking(false).unwrap();

        queued.fetch_add(b"unit".len(), Ordering::AcqRel);
        encoded.send(vec![b"unit".to_vec()]).unwrap();
        let mut got = [0; 11];
        (&ours).read_exact(&mut got).unwrap();
        assert_eq!(&got, b"unitremoved");
        drop(tx);
        thread.join().unwrap();
    }
}
