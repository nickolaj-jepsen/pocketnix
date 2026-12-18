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
use std::collections::VecDeque;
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
use std::time::Duration;
use std::time::Instant;

use anyhow::Result;
use serde_json::Value;
use serde_json::json;
use smithay::reexports::calloop::ping::Ping;
use smithay::reexports::wayland_server::protocol::wl_callback::WlCallback;
use smithay::reexports::wayland_server::protocol::wl_output;
use smithay::wayland::compositor;

use crate::guestram::Frames;
use crate::guestram::Loan;
use crate::protocol;
use crate::protocol::Commit;
use crate::protocol::ContentHash;
use crate::protocol::Rect;
use crate::scene::Layer;
use crate::scene::SceneView;
use crate::scene::ToplevelView;
use crate::scene::WindowView;
use crate::stats::Stats;
use crate::surface::Mirror;
use crate::surface::PixelFormat;
use crate::surface::Surf;
use crate::surface::with_surf;
use crate::video;
use crate::video::Busy;
use crate::video::EncoderFactory;
use crate::video::Pending;
use crate::video::Track;
use crate::video::Unit;

/// Above this many queued bytes the compositor stops sending content until
/// the writer catches up; below half of it, it resumes.
const BACKLOG: usize = 16 << 20;

/// The most unpresented groups remembered per window.
const MAX_UNPRESENTED: usize = 64;

/// How many bytes of groups older than a window's newest may be on their
/// way to the screen while its clients draw the next frame: past that, more
/// frames only queue in the transport and show later.
const IN_FLIGHT_BYTES: usize = 1 << 20;

/// Data at least this big goes as PAGES to an app that maps guest RAM:
/// smaller data costs a frame buffer slot for little gain.
const PAGES_ABOVE: usize = 256 << 10;

/// The most frames a second a window gets while nobody touches it, unless
/// `--animation-rate` says.
pub const ANIMATION_RATE: f64 = 60.0;

/// How long after input a window keeps the display's full rate: as long as a
/// flick goes on scrolling after the finger lifts.
const LIVELY: Duration = Duration::from_secs(2);

/// The share of its distance to the display's frames, as a divisor, that a
/// limited window's next frame makes up at each PRESENTED.
const STEER: u64 = 8;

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

/// The seq the app must present before the callbacks of a window's newest
/// group fire, or None to fire them now. `unpresented` holds the window's
/// unpresented groups, oldest first, newest included: each one's last seq
/// and its bytes on the wire. At most `frames_in_flight` of them stay
/// unpresented when the callbacks fire, and those older than the newest
/// hold at most IN_FLIGHT_BYTES.
fn callback_wait(unpresented: &VecDeque<(u32, usize)>, frames_in_flight: usize) -> Option<u32> {
    let n = unpresented.len();
    let (mut stay, mut ahead) = (0, 0);
    while stay + 1 < frames_in_flight && stay < n {
        if stay > 0 {
            ahead += unpresented[n - 1 - stay].1;
            if ahead > IN_FLIGHT_BYTES {
                break;
            }
        }
        stay += 1;
    }
    n.checked_sub(stay + 1).map(|i| unpresented[i].0)
}

/// How far an untouched window's frames are apart, at the least.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Limit {
    /// Whole display frames, as motion is only even on those.
    interval: Duration,
    /// One display frame.
    frame: Duration,
}

impl Limit {
    /// None where the display isn't at least twice as fast as `rate`, or with a `rate` of 0.
    pub fn new(refresh_mhz: i32, rate: f64) -> Option<Self> {
        let refresh = refresh_mhz as f64 / 1000.0;
        // Displays run a little off their nominal rate: 119.88 Hz is twice 60.
        let frames = ((refresh + 1.0) / rate).floor();
        (rate > 0.0 && frames >= 2.0)
            .then(|| Self { interval: Duration::from_secs_f64(frames / refresh), frame: Duration::from_secs_f64(1.0 / refresh) })
    }
}

/// When one window's callbacks may fire.
#[derive(Default)]
struct Cadence {
    next: Option<Instant>,
    lively_until: Option<Instant>,
}

impl Cadence {
    /// When callbacks that could fire at `now` have to wait until, if they do.
    fn wait(&self, now: Instant, limit: Option<Limit>) -> Option<Instant> {
        limit?;
        if self.lively_until.is_some_and(|t| now < t) {
            return None;
        }
        self.next.filter(|next| now < *next)
    }

    fn fired(&mut self, now: Instant, limit: Option<Limit>) {
        self.next = limit.map(|Limit { interval, .. }| match self.next {
            // A little late: the next one is due as if this one hadn't been, or
            // callbacks that wait on PRESENTED too would lose whole display frames.
            Some(next) if now >= next && now - next < interval => next + interval,
            _ => now + interval,
        });
    }

    /// The consumer showed a frame at `now`. Our clock isn't the display's, so left alone the
    /// callbacks drift across the moment it takes a frame, and frames around that show unevenly.
    /// This steers them to right after it, a little at a time as `now` jitters.
    fn presented(&mut self, now: Instant, limit: Option<Limit>) {
        let (Some(next), Some(Limit { frame, .. })) = (self.next, limit) else { return };
        let Some(ahead) = next.checked_duration_since(now) else { return };
        let frame = frame.as_nanos() as u64;
        let past = ahead.as_nanos() as u64 % frame;
        self.next = Some(if past <= frame / 2 {
            next - Duration::from_nanos(past / STEER)
        } else {
            next + Duration::from_nanos((frame - past) / STEER)
        });
    }
}

/// Frame callbacks of the windows an emitter shows, paced by what its
/// consumer has presented, and for a window nobody touches by a
/// [Limit] too.
struct Pacer {
    /// Per window id, callbacks sent with a commit, with the seq that must
    /// be presented before they fire.
    held: HashMap<u32, Vec<(u32, WlCallback)>>,
    /// Per window id, the groups sent and not yet presented, oldest first:
    /// the last seq of each, and its bytes on the wire.
    unpresented: HashMap<u32, VecDeque<(u32, usize)>>,
    frames_in_flight: usize,
    limit: Option<Limit>,
    /// Per window id, kept until the window goes.
    cadences: HashMap<u32, Cadence>,
    /// Per window id, callbacks that only wait for its cadence.
    due: HashMap<u32, Vec<WlCallback>>,
}

impl Pacer {
    fn new(frames_in_flight: usize) -> Self {
        Self {
            held: HashMap::new(),
            unpresented: HashMap::new(),
            frames_in_flight,
            limit: None,
            cadences: HashMap::new(),
            due: HashMap::new(),
        }
    }

    /// Fires `callbacks`, which nothing else holds back, and those already
    /// due for `window`, or keeps them all until its cadence allows.
    fn release(&mut self, window: u32, callbacks: Vec<WlCallback>, time: u32, stats: &mut Stats) {
        let now = Instant::now();
        let cadence = self.cadences.entry(window).or_default();
        if cadence.wait(now, self.limit).is_some() {
            if !callbacks.is_empty() {
                stats.add("callbacksDelayed", callbacks.len() as u64);
                self.due.entry(window).or_default().extend(callbacks);
            }
            return;
        }
        let mut fire = self.due.remove(&window).unwrap_or_default();
        fire.extend(callbacks);
        if fire.is_empty() {
            return;
        }
        cadence.fired(now, self.limit);
        stats.add("callbacksFired", fire.len() as u64);
        fire.into_iter().for_each(|cb| cb.done(time));
    }

    /// Someone is using `window`: it gets the display's full rate for a while.
    fn touched(&mut self, window: u32, time: u32, stats: &mut Stats) {
        self.cadences.entry(window).or_default().lively_until = Some(Instant::now() + LIVELY);
        self.release(window, Vec::new(), time, stats);
    }

    /// Fires what its window's cadence allows by now, and returns when the next of the rest may.
    fn tick(&mut self, limit: Option<Limit>, time: u32, stats: &mut Stats) -> Option<Instant> {
        self.limit = limit;
        let windows: Vec<u32> = self.due.keys().copied().collect();
        for window in windows {
            self.release(window, Vec::new(), time, stats);
        }
        self.due.keys().filter_map(|w| self.cadences.get(w)?.next).min()
    }

    /// A group for `window` ending at `seq` went out with `callbacks`.
    /// A window the app doesn't show gets no PRESENTED, so its callbacks wait for one.
    fn group_sent(&mut self, window: &WindowView, seq: u32, bytes: usize, callbacks: Vec<WlCallback>, time: u32, stats: &mut Stats) {
        let unpresented = self.unpresented.entry(window.id).or_default();
        unpresented.push_back((seq, bytes));
        if unpresented.len() > MAX_UNPRESENTED {
            unpresented.pop_front();
        }
        if callbacks.is_empty() {
            return;
        }
        match callback_wait(unpresented, if window.visible { self.frames_in_flight } else { 1 }) {
            Some(wait) => {
                self.held.entry(window.id).or_default().extend(callbacks.into_iter().map(|cb| (wait, cb)));
            }
            None => self.release(window.id, callbacks, time, stats),
        }
    }

    /// The consumer showed `window`'s groups up to `seq`.
    fn presented(&mut self, window: u32, seq: u32, time: u32, stats: &mut Stats) {
        if let Some(unpresented) = self.unpresented.get_mut(&window) {
            while unpresented.front().is_some_and(|(s, _)| *s <= seq) {
                unpresented.pop_front();
            }
        }
        if let Some(cadence) = self.cadences.get_mut(&window) {
            cadence.presented(Instant::now(), self.limit);
        }
        let Some(held) = self.held.get_mut(&window) else { return };
        let shown: Vec<WlCallback> = held.extract_if(.., |(s, _)| *s <= seq).map(|(_, cb)| cb).collect();
        if !shown.is_empty() {
            self.release(window, shown, time, stats);
        }
    }

    /// Nothing will present an unmapped window.
    fn window_gone(&mut self, window: u32, time: u32) {
        self.unpresented.remove(&window);
        self.cadences.remove(&window);
        let due = self.due.remove(&window).unwrap_or_default();
        let held = self.held.remove(&window).unwrap_or_default().into_iter().map(|(_, cb)| cb);
        due.into_iter().chain(held).for_each(|cb| cb.done(time));
    }

    /// The callbacks still waiting, per window, for whoever shows it next.
    fn into_held(self) -> impl Iterator<Item = (u32, Vec<WlCallback>)> {
        let held = self.held.into_iter().map(|(window, held)| (window, held.into_iter().map(|(_, cb)| cb).collect()));
        self.due.into_iter().chain(held)
    }
}

/// What the app was last sent for a surface.
#[derive(Clone, PartialEq, Debug)]
struct Sent {
    /// Buffer size and format, None when hidden.
    content: Option<(u32, u32, PixelFormat)>,
    placement: Placement,
}

/// A COMMIT's placement fields: everything but content.
#[derive(Clone, Copy, PartialEq, Debug, Default)]
struct Placement {
    z: u16,
    x: i32,
    y: i32,
    dst_width: u32,
    dst_height: u32,
    src: (u32, u32, u32, u32),
    transform: u8,
}

/// What the app holds of one surface. It starts without any, so everything
/// it's first sent is whole: that is its replay.
#[derive(Default)]
struct SurfaceWire {
    /// How far into the surface's [crate::scene::DamageLog] its copy goes.
    seq: u64,
    sent: Option<Sent>,
    busy: Busy,
    /// Set while the surface is in video, by docs/gui-protocol.md's meaning.
    video: Option<Track>,
    /// The app asked for a keyframe that hasn't gone yet.
    keyframe: bool,
}

/// What this connection allows of video, for as long as the connection lasts.
struct VideoOffer {
    /// None without an encoder to run.
    encoders: Option<Arc<dyn EncoderFactory>>,
    /// The hello's `videoSurfaces` if it offered a codec we know: 0 is no video at all.
    surfaces: usize,
    /// Surfaces the app said it can't decode, by `video-pixels`. They outlive a [SurfaceWire].
    pixels_only: HashSet<u32>,
    /// Surfaces whose encoder failed: a restarted one would only fail the same way.
    failed: HashSet<u32>,
    shared: Arc<video::Shared>,
}

impl VideoOffer {
    fn allows(&self, surface: u32) -> bool {
        self.surfaces > 0 && self.encoders.is_some() && !self.pixels_only.contains(&surface) && !self.failed.contains(&surface)
    }
}

/// What goes down the connection, in order.
enum Out {
    Frame(Vec<u8>),
    Unit(Unit),
}

/// A COMMIT ready to send.
struct Built {
    commit: Commit,
    /// Its encoded data.
    data: Vec<u8>,
    /// Its content hash, when asked for.
    hash: Option<u64>,
    /// The frame buffer slot a PAGES commit lends the app.
    loan: Option<Loan>,
    /// A VIDEO commit's picture, for which `data` stays empty.
    picture: Option<Pending>,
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

fn to_px(v: i32, scale: f64) -> i32 {
    (v as f64 * scale).round() as i32
}

fn toplevel_json(window: &WindowView, t: &ToplevelView) -> Value {
    let scale = window.scale;
    json!({
        "type": "toplevel",
        "id": t.id,
        "window": window.id,
        "parent": t.parent,
        "title": t.title,
        "appId": t.app_id,
        "app": t.app,
        "launch": t.launch,
        "tab": t.tab,
        "width": to_px(t.size.w, scale),
        "height": to_px(t.size.h, scale),
        "minWidth": to_px(t.min_size.w, scale),
        "minHeight": to_px(t.min_size.h, scale),
        "maxWidth": to_px(t.max_size.w, scale),
        "maxHeight": to_px(t.max_size.h, scale),
        "scale": scale,
        "decoration": if t.server_side { "server" } else { "client" },
        "touch": t.touch,
    })
}

fn wire_format(format: PixelFormat) -> u8 {
    match format {
        PixelFormat::Rgba8888 => protocol::FORMAT_RGBA8888,
        PixelFormat::Rgbx8888 => protocol::FORMAT_RGBX8888,
    }
}

/// The wire bytes of `rects`, rows in rect order.
fn pack(m: &Mirror, rects: &[Rect]) -> Vec<u8> {
    let row = m.width as usize * 4;
    let len: u64 = rects.iter().map(|r| r.area() * 4).sum();
    let mut out = Vec::with_capacity(len as usize);
    for r in rects {
        let (x, w) = (r.x as usize * 4, r.w as usize * 4);
        for y in r.y as usize..(r.y + r.h) as usize {
            out.extend_from_slice(&m.pixels[y * row + x..y * row + x + w]);
        }
    }
    out
}

fn content_hash(m: &Mirror) -> u64 {
    let mut h = ContentHash::default();
    h.update(&m.pixels);
    h.finish()
}

/// The COMMIT a surface needs, if any. `force` (pending frame callbacks)
/// asks for one even when nothing changed; `frames`, an app that maps guest
/// RAM's frame buffers, carries big data as PAGES.
#[allow(clippy::too_many_arguments)]
fn build_commit(
    s: &Surf,
    wire: &mut SurfaceWire,
    layer: &Layer,
    window: &WindowView,
    z: u16,
    hash: bool,
    force: bool,
    frames: Option<&mut Frames>,
    video: &mut VideoOffer,
    in_video: &mut usize,
    stats: &mut Stats,
) -> Option<Built> {
    let scale = window.scale;
    let x = to_px(layer.loc.x, scale);
    let y = to_px(layer.loc.y, scale);
    let placement = Placement {
        z,
        x,
        y,
        dst_width: (to_px(layer.loc.x + layer.size.w, scale) - x).max(0) as u32,
        dst_height: (to_px(layer.loc.y + layer.size.h, scale) - y).max(0) as u32,
        src: s.src_rect(),
        transform: wl_output::Transform::from(s.transform) as u8,
    };
    let sent = wire.sent.clone();
    let mut commit = Commit {
        surface: layer.id,
        window: window.id,
        z,
        x,
        y,
        ..Default::default()
    };
    let Some(m) = &s.mirror else {
        if leave_video(wire, in_video, stats) {
            wire.busy.reset();
        }
        let had = sent.as_ref().is_some_and(|p| p.content.is_some());
        if !had && !force {
            return None;
        }
        commit.flags = protocol::FLAG_HIDDEN;
        stats.add("commitsHidden", 1);
        wire.sent = Some(Sent { content: None, placement });
        return Some(Built { commit, data: Vec::new(), hash: None, loan: None, picture: None });
    };
    commit.format = wire_format(m.format);
    commit.width = m.width;
    commit.height = m.height;
    commit.dst_width = placement.dst_width;
    commit.dst_height = placement.dst_height;
    (commit.src_x, commit.src_y, commit.src_width, commit.src_height) = placement.src;
    commit.transform = placement.transform;

    let content = (m.width, m.height, m.format);
    let pack_start = std::time::Instant::now();
    let delta = s.log.since(wire.seq, m.width as u64 * m.height as u64, protocol::MAX_RECTS);
    wire.seq = s.log.seq();

    let changed = delta.full || delta.scroll.is_some() || !delta.rects.is_empty();
    if changed {
        wire.busy.saw(pack_start, damaged_fraction(&delta, m));
    }
    let can_go = video.allows(layer.id)
        && window.visible
        && (m.format == PixelFormat::Rgbx8888 || s.opaque)
        && video::worth_encoding(m.width, m.height)
        && (placement.transform == 0 || (m.width % 2 == 0 && m.height % 2 == 0));
    let stays = wire.video.as_ref().is_some_and(|t| {
        if t.failed() {
            video.failed.insert(layer.id);
        }
        can_go && !t.failed() && (t.width, t.height) == (m.width, m.height) && t.has_room() && wire.busy.should_stay(pack_start)
    });
    let mut left = !stays && leave_video(wire, in_video, stats);
    if left {
        wire.busy.reset();
    }
    let mut idr = std::mem::take(&mut wire.keyframe) && stays;
    if !left && !stays && can_go && changed && *in_video < video.surfaces && wire.busy.should_enter(pack_start)
        && let Some(encoders) = video.encoders.clone()
    {
        match Track::start(encoders, m.width, m.height, video.shared.clone()) {
            Ok(track) => {
                wire.video = Some(track);
                *in_video += 1;
                idr = true;
                stats.add("videoEntered", 1);
            }
            Err(e) => {
                tracing::warn!("video encoder: {e:#}");
                video.failed.insert(layer.id);
            }
        }
    }
    let video_sent = Sent { content: Some((m.width, m.height, PixelFormat::Rgbx8888)), placement };
    if changed || idr {
        let picture = wire.video.as_ref().map(|track| track.take_picture(&m.pixels, idr));
        match picture {
            Some(Some(picture)) => {
                commit.flags = protocol::FLAG_BUFFER | if idr { protocol::FLAG_FULL } else { 0 };
                commit.format = protocol::FORMAT_RGBX8888;
                commit.encoding = protocol::ENCODING_VIDEO;
                commit.rects = vec![Rect { x: 0, y: 0, w: m.width, h: m.height }];
                wire.sent = Some(video_sent);
                stats.add(if idr { "commitsVideoFull" } else { "commitsVideo" }, 1);
                stats.time("packNs", pack_start.elapsed());
                return Some(Built { commit, data: Vec::new(), hash: None, loan: None, picture: Some(picture) });
            }
            // Only the event loop takes a slot, and it looked for one above; pixels are right regardless.
            Some(None) => left = leave_video(wire, in_video, stats),
            None => {}
        }
    } else if wire.video.is_some() {
        if sent.as_ref().map(|p| p.placement) == Some(placement) && !force {
            return None;
        }
        commit.format = protocol::FORMAT_RGBX8888;
        wire.sent = Some(video_sent);
        stats.add("commitsPlacement", 1);
        return Some(Built { commit, data: Vec::new(), hash: None, loan: None, picture: None });
    }

    let app_has = !left && sent.as_ref().is_some_and(|p| p.content == Some(content));
    // A whole buffer's data is the mirror as it is; anything less is packed.
    let mut data = std::borrow::Cow::Borrowed(&[][..]);
    if !app_has || delta.full {
        commit.flags = protocol::FLAG_BUFFER | protocol::FLAG_FULL;
        commit.rects = vec![Rect { x: 0, y: 0, w: m.width, h: m.height }];
        data = std::borrow::Cow::Borrowed(&m.pixels);
    } else if delta.scroll.is_some() || !delta.rects.is_empty() {
        commit.flags = protocol::FLAG_BUFFER;
        if let Some(dy) = delta.scroll {
            commit.flags |= protocol::FLAG_SCROLL;
            commit.scroll = dy;
        }
        commit.rects = delta.rects;
        data = std::borrow::Cow::Owned(pack(m, &commit.rects));
    } else if sent.as_ref().map(|p| p.placement) == Some(placement) && !force {
        return None;
    }
    let kind = match commit.flags {
        f if f & protocol::FLAG_FULL != 0 => "commitsFull",
        f if f & protocol::FLAG_SCROLL != 0 => "commitsScroll",
        f if f & protocol::FLAG_BUFFER != 0 => "commitsDamage",
        _ => "commitsPlacement",
    };
    stats.add(kind, 1);
    stats.time("packNs", pack_start.elapsed());
    let mut hashed = None;
    if commit.flags & protocol::FLAG_BUFFER != 0 && hash {
        let h = content_hash(m);
        commit.flags |= protocol::FLAG_HASH;
        commit.hash = h;
        hashed = Some(h);
    }
    commit.encoding = protocol::ENCODING_RAW;
    let mut loan = None;
    if let Some(frames) = frames.filter(|_| data.len() >= PAGES_ABOVE) {
        let start = std::time::Instant::now();
        if let Some((l, pages)) = frames.put(&data) {
            stats.add("pixelBytes", data.len() as u64);
            stats.add("commitsPages", 1);
            stats.time("pagesNs", start.elapsed());
            commit.encoding = protocol::ENCODING_PAGES;
            data = std::borrow::Cow::Owned(pages);
            loan = Some(l);
        }
    }
    if loan.is_none() && !data.is_empty() {
        stats.add("pixelBytes", data.len() as u64);
        let compress_start = std::time::Instant::now();
        let mut shards = Vec::new();
        let packed = protocol::compress(&data, &mut shards);
        stats.time("compressNs", compress_start.elapsed());
        stats.shards(&shards);
        match packed {
            Some(packed) => {
                commit.encoding = protocol::ENCODING_ZSTD;
                data = std::borrow::Cow::Owned(packed);
            }
            None => stats.add("sentRaw", 1),
        }
    }
    let data = data.into_owned();
    wire.sent = Some(Sent { content: Some(content), placement });
    Some(Built { commit, data, hash: hashed, loan, picture: None })
}

/// Takes a surface out of video, if it's in it. Its next commit has to be a pixel commit and FULL.
fn leave_video(wire: &mut SurfaceWire, in_video: &mut usize, stats: &mut Stats) -> bool {
    if wire.video.take().is_none() {
        return false;
    }
    *in_video -= 1;
    wire.keyframe = false;
    stats.add("videoLeft", 1);
    true
}

/// How much of the buffer a delta redraws, for [Busy].
fn damaged_fraction(delta: &crate::scene::Delta, m: &Mirror) -> f32 {
    if delta.full {
        return 1.0;
    }
    let area: u64 = delta.rects.iter().map(Rect::area).sum();
    (area as f64 / (m.width as u64 * m.height as u64).max(1) as f64).min(1.0) as f32
}

#[cfg(test)]
mod tests {
    use super::*;

    fn groups(g: &[(u32, usize)]) -> VecDeque<(u32, usize)> {
        g.iter().copied().collect()
    }

    #[test]
    fn one_in_flight_waits_for_the_newest_group() {
        assert_eq!(callback_wait(&groups(&[(4, 100)]), 1), Some(4));
    }

    #[test]
    fn small_groups_keep_frames_in_flight() {
        assert_eq!(callback_wait(&groups(&[(4, 100)]), 3), None);
        assert_eq!(callback_wait(&groups(&[(4, 100), (5, 100)]), 3), None);
        assert_eq!(callback_wait(&groups(&[(4, 100), (5, 100), (6, 100)]), 3), Some(4));
    }

    #[test]
    fn large_older_groups_shorten_the_pipeline() {
        let big = 8 << 20;
        assert_eq!(callback_wait(&groups(&[(4, big), (5, big)]), 3), Some(4));
        assert_eq!(callback_wait(&groups(&[(4, 100), (5, big)]), 3), None);
    }

    /// Two display frames.
    const APART: Duration = Duration::from_millis(16);
    const LIMIT: Option<Limit> = Some(Limit { interval: APART, frame: Duration::from_millis(8) });

    #[test]
    fn an_animations_frames_are_whole_display_frames() {
        let ms = |refresh, rate| Limit::new(refresh, rate).map(|l| l.interval.as_secs_f64() * 1000.0);
        assert!((ms(120_000, 60.0).unwrap() - 16.667).abs() < 0.001);
        assert!((ms(119_880, 60.0).unwrap() - 16.683).abs() < 0.001);
        assert!((ms(144_000, 60.0).unwrap() - 13.889).abs() < 0.001);
        assert_eq!(ms(90_000, 60.0), None);
        assert_eq!(ms(60_000, 60.0), None);
        assert_eq!(ms(120_000, 0.0), None);
    }

    #[test]
    fn a_window_that_draws_now_and_then_never_waits() {
        let t = Instant::now();
        let mut c = Cadence::default();
        assert_eq!(c.wait(t, LIMIT), None);
        c.fired(t, LIMIT);
        assert_eq!(c.wait(t + APART / 2, LIMIT), Some(t + APART));
        assert_eq!(c.wait(t + APART, LIMIT), None);
        c.fired(t + APART * 10, LIMIT);
        assert_eq!(c.wait(t + APART * 10, LIMIT), Some(t + APART * 11));
    }

    #[test]
    fn a_late_frame_doesnt_delay_the_ones_after_it() {
        let t = Instant::now();
        let mut c = Cadence::default();
        c.fired(t, LIMIT);
        c.fired(t + APART + APART / 4, LIMIT);
        assert_eq!(c.wait(t + APART + APART / 2, LIMIT), Some(t + APART * 2));
    }

    #[test]
    fn a_touched_window_has_the_full_rate_for_a_while() {
        let t = Instant::now();
        let mut c = Cadence { next: None, lively_until: Some(t + LIVELY) };
        c.fired(t, LIMIT);
        assert_eq!(c.wait(t, LIMIT), None);
        let after = t + LIVELY;
        c.fired(after, LIMIT);
        assert_eq!(c.wait(after, LIMIT), Some(after + APART));
    }

    #[test]
    fn frames_settle_right_after_the_displays() {
        // From either side of the display's frames, which come every 8 ms from `t` on.
        for start in [3, 5] {
            let t = Instant::now();
            let mut c = Cadence::default();
            let mut now = t + Duration::from_millis(start);
            for i in 1..100 {
                c.fired(now, LIMIT);
                c.presented(t + APART * i, LIMIT);
                now = c.next.unwrap();
            }
            let off = (now - t).as_micros() % 8000;
            assert!(off.min(8000 - off) < 100, "{off} us past a display frame from {start} ms");
        }
    }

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

    #[test]
    fn packing_takes_the_rects_rows_in_order() {
        let mut s = Surf::new(1);
        s.apply_buffer(&[1, 2, 3, 4, 5, 6, 7, 8], 2, 1, 8, PixelFormat::Rgba8888, vec![]);
        let m = s.mirror.as_ref().unwrap();
        assert_eq!(pack(m, &[Rect { x: 1, y: 0, w: 1, h: 1 }]), vec![7, 6, 5, 8]);
    }
}
