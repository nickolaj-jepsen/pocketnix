//! An emitter turns the scene into something a consumer shows, and paces the
//! windows it shows. One lives per connection: a new one holds nothing, so
//! its first flush is whole.
//!
//! [GuiEmitter] speaks the GUI protocol: window metadata, surface membership
//! and one group of commits per changed window, after each dispatch. A second
//! emitter's counters go under a prefix of its own (`video.*`): the unprefixed
//! ones are this one's, and `pocketnix bench report` reads them.

use std::collections::HashMap;
use std::collections::VecDeque;
use std::io::BufWriter;
use std::io::Write;
use std::os::unix::net::UnixStream;
use std::path::Path;
use std::sync::Arc;
use std::sync::atomic::AtomicBool;
use std::sync::atomic::AtomicUsize;
use std::sync::atomic::Ordering;
use std::sync::mpsc;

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

/// Above this many queued bytes the compositor stops sending content until
/// the writer catches up; below half of it, it resumes.
const BACKLOG: usize = 16 << 20;

/// The most unpresented groups remembered per window.
const MAX_UNPRESENTED: usize = 64;

/// How many of a visible window's groups may be on their way to the screen
/// while its clients draw the next frame, unless `--frames-in-flight` says.
pub const FRAMES_IN_FLIGHT: usize = 3;

/// How many bytes of groups older than a window's newest may be on their
/// way to the screen while its clients draw the next frame: past that, more
/// frames only queue in the transport and show later.
const IN_FLIGHT_BYTES: usize = 1 << 20;

/// Data at least this big goes as PAGES to an app that maps guest RAM:
/// smaller data costs a frame buffer slot for little gain.
const PAGES_ABOVE: usize = 256 << 10;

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

/// Frame callbacks of the windows an emitter shows, paced by what its
/// consumer has presented.
struct Pacer {
    /// Per window id, callbacks sent with a commit, with the seq that must
    /// be presented before they fire.
    held: HashMap<u32, Vec<(u32, WlCallback)>>,
    /// Per window id, the groups sent and not yet presented, oldest first:
    /// the last seq of each, and its bytes on the wire.
    unpresented: HashMap<u32, VecDeque<(u32, usize)>>,
    frames_in_flight: usize,
}

impl Pacer {
    fn new(frames_in_flight: usize) -> Self {
        Self { held: HashMap::new(), unpresented: HashMap::new(), frames_in_flight }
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
            None => {
                stats.add("callbacksFired", callbacks.len() as u64);
                callbacks.into_iter().for_each(|cb| cb.done(time));
            }
        }
    }

    /// The consumer showed `window`'s groups up to `seq`.
    fn presented(&mut self, window: u32, seq: u32, time: u32, stats: &mut Stats) {
        let mut fired = 0;
        if let Some(unpresented) = self.unpresented.get_mut(&window) {
            while unpresented.front().is_some_and(|(s, _)| *s <= seq) {
                unpresented.pop_front();
            }
        }
        if let Some(held) = self.held.get_mut(&window) {
            held.retain(|(s, cb)| {
                if *s <= seq {
                    cb.done(time);
                    fired += 1;
                    false
                } else {
                    true
                }
            });
        }
        stats.add("callbacksFired", fired);
    }

    /// Nothing will present an unmapped window.
    fn window_gone(&mut self, window: u32, time: u32) {
        self.unpresented.remove(&window);
        for (_, cb) in self.held.remove(&window).unwrap_or_default() {
            cb.done(time);
        }
    }

    /// The callbacks still waiting, per window, for whoever shows it next.
    fn into_held(self) -> impl Iterator<Item = (u32, Vec<WlCallback>)> {
        self.held.into_iter().map(|(window, held)| (window, held.into_iter().map(|(_, cb)| cb).collect()))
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
}

/// The GUI protocol's outbound half of one connection.
pub struct GuiEmitter {
    tx: mpsc::Sender<Vec<u8>>,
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
}

impl GuiEmitter {
    /// Starts the writer thread for `stream`. `wake` pings the event loop
    /// when a backlogged emitter can take more; `guest_socket` is where
    /// frame buffers come from.
    pub fn new(stream: UnixStream, guest_socket: Arc<Path>, frames_in_flight: usize, log_hashes: bool, wake: Ping) -> Result<Self> {
        let (tx, rx) = mpsc::channel();
        let queued = Arc::new(AtomicUsize::new(0));
        let discard = Arc::new(AtomicBool::new(false));
        let starved = Arc::new(AtomicBool::new(false));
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
        })
    }

    /// What the app's hello asked of this connection.
    pub fn configure(&mut self, hashes: bool, guest_ram: bool) {
        self.hashes = hashes;
        self.guest_ram = guest_ram;
    }

    pub fn send(&self, frame: Vec<u8>) {
        self.queued.fetch_add(frame.len(), Ordering::AcqRel);
        if self.tx.send(frame).is_err() {
            self.discard.store(true, Ordering::Release);
        }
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

        let mut group: Vec<Built> = Vec::new();
        let mut callbacks: Vec<WlCallback> = Vec::new();
        let mut frames = self.guest_ram.then_some(&mut self.frames);
        let hash = want_hash || self.log_hashes;
        for (z, layer) in layers.iter().enumerate() {
            let wire = self.wire.entry(layer.id).or_default();
            let built = compositor::with_states(&layer.surface, |d| {
                with_surf(d, |s| {
                    let mut mine = std::mem::take(&mut s.callbacks);
                    let built = build_commit(s, wire, layer, window, z as u16, hash, !mine.is_empty(), frames.as_deref_mut(), stats);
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
        for (i, Built { mut commit, data, hash, loan }) in group.into_iter().enumerate() {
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
            for frame in commit.encode(&data) {
                sent += frame.len();
                self.send(frame);
            }
        }
        stats.add("bytesSent", sent as u64);
        stats.add("groupsSent", 1);
        stats.sent(window.id, seq);
        stats.record("groupBuild", start.elapsed());
        self.pacer.group_sent(window, seq, sent, callbacks, scene.time_ms(), stats);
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
        self.emit_removals(scene);
        let windows = scene.windows;
        for window in windows {
            self.emit_window(window, scene, stats);
        }
    }
}

fn writer(
    stream: UnixStream,
    rx: mpsc::Receiver<Vec<u8>>,
    queued: Arc<AtomicUsize>,
    discard: Arc<AtomicBool>,
    starved: Arc<AtomicBool>,
    wake: Ping,
) {
    let mut out = BufWriter::with_capacity(1 << 16, stream);
    while let Ok(mut frame) = rx.recv() {
        loop {
            if discard.load(Ordering::Acquire) {
                return;
            }
            let len = frame.len();
            if out.write_all(&frame).is_err() {
                discard.store(true, Ordering::Release);
                return;
            }
            let left = queued.fetch_sub(len, Ordering::AcqRel) - len;
            if left < BACKLOG / 2 && starved.swap(false, Ordering::AcqRel) {
                wake.ping();
            }
            match rx.try_recv() {
                Ok(next) => frame = next,
                Err(_) => break,
            }
        }
        if out.flush().is_err() {
            discard.store(true, Ordering::Release);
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
        let had = sent.as_ref().is_some_and(|p| p.content.is_some());
        if !had && !force {
            return None;
        }
        commit.flags = protocol::FLAG_HIDDEN;
        stats.add("commitsHidden", 1);
        wire.sent = Some(Sent { content: None, placement });
        return Some(Built { commit, data: Vec::new(), hash: None, loan: None });
    };
    commit.format = wire_format(m.format);
    commit.width = m.width;
    commit.height = m.height;
    commit.dst_width = placement.dst_width;
    commit.dst_height = placement.dst_height;
    (commit.src_x, commit.src_y, commit.src_width, commit.src_height) = placement.src;
    commit.transform = placement.transform;

    let content = (m.width, m.height, m.format);
    let app_has = sent.as_ref().is_some_and(|p| p.content == Some(content));
    // A whole buffer's data is the mirror as it is; anything less is packed.
    let mut data = std::borrow::Cow::Borrowed(&[][..]);
    let pack_start = std::time::Instant::now();
    let delta = s.log.since(wire.seq, m.width as u64 * m.height as u64, protocol::MAX_RECTS);
    wire.seq = s.log.seq();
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
    Some(Built { commit, data, hash: hashed, loan })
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

    #[test]
    fn packing_takes_the_rects_rows_in_order() {
        let mut s = Surf::new(1);
        s.apply_buffer(&[1, 2, 3, 4, 5, 6, 7, 8], 2, 1, 8, PixelFormat::Rgba8888, vec![]);
        let m = s.mirror.as_ref().unwrap();
        assert_eq!(pack(m, &[Rect { x: 1, y: 0, w: 1, h: 1 }]), vec![7, 6, 5, 8]);
    }
}
