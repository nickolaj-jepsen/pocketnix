//! Drives the compositor binary through its sockets: Wayland clients draw,
//! and a GUI client decodes what the app would get. The decoder here follows
//! docs/gui-protocol.md on its own, so it checks the compositor against the
//! spec rather than against itself.

use std::collections::HashMap;
use std::io::BufRead;
use std::io::BufReader;
use std::io::Read;
use std::io::Write;
use std::os::fd::AsFd;
use std::os::fd::AsRawFd;
use std::os::fd::FromRawFd;
use std::os::fd::OwnedFd;
use std::os::unix::fs::FileExt;
use std::os::unix::fs::PermissionsExt;
use std::os::unix::net::UnixStream;
use std::path::Path;
use std::path::PathBuf;
use std::process::Child;
use std::process::Command;
use std::process::Stdio;
use std::sync::Arc;
use std::sync::Mutex;
use std::time::Duration;
use std::time::Instant;

use serde_json::Value;
use serde_json::json;
use wayland_client::Connection;
use wayland_client::Dispatch;
use wayland_client::EventQueue;
use wayland_client::QueueHandle;
use wayland_client::WEnum;
use wayland_client::globals::GlobalListContents;
use wayland_client::globals::registry_queue_init;
use wayland_client::protocol::wl_buffer::WlBuffer;
use wayland_client::protocol::wl_callback;
use wayland_client::protocol::wl_callback::WlCallback;
use wayland_client::protocol::wl_compositor::WlCompositor;
use wayland_client::protocol::wl_data_device;
use wayland_client::protocol::wl_data_device::WlDataDevice;
use wayland_client::protocol::wl_data_device_manager::DndAction;
use wayland_client::protocol::wl_data_device_manager::WlDataDeviceManager;
use wayland_client::protocol::wl_data_offer::WlDataOffer;
use wayland_client::protocol::wl_data_source;
use wayland_client::protocol::wl_data_source::WlDataSource;
use wayland_client::protocol::wl_keyboard;
use wayland_client::protocol::wl_keyboard::WlKeyboard;
use wayland_client::protocol::wl_pointer;
use wayland_client::protocol::wl_pointer::WlPointer;
use wayland_client::protocol::wl_output;
use wayland_client::protocol::wl_region::WlRegion;
use wayland_client::protocol::wl_registry::WlRegistry;
use wayland_client::protocol::wl_seat;
use wayland_client::protocol::wl_seat::WlSeat;
use wayland_client::protocol::wl_shm;
use wayland_client::protocol::wl_shm::WlShm;
use wayland_client::protocol::wl_shm_pool::WlShmPool;
use wayland_client::protocol::wl_subcompositor::WlSubcompositor;
use wayland_client::protocol::wl_subsurface::WlSubsurface;
use wayland_client::protocol::wl_surface::WlSurface;
use wayland_client::protocol::wl_touch;
use wayland_client::protocol::wl_touch::WlTouch;
use wayland_protocols::xdg::activation::v1::client::xdg_activation_v1::XdgActivationV1;
use wayland_protocols::xdg::dialog::v1::client::xdg_dialog_v1::XdgDialogV1;
use wayland_protocols::xdg::dialog::v1::client::xdg_wm_dialog_v1::XdgWmDialogV1;
use wayland_protocols::xdg::shell::client::xdg_popup;
use wayland_protocols::xdg::shell::client::xdg_popup::XdgPopup;
use wayland_protocols::xdg::shell::client::xdg_positioner;
use wayland_protocols::xdg::shell::client::xdg_positioner::XdgPositioner;
use wayland_protocols::xdg::shell::client::xdg_surface;
use wayland_protocols::xdg::shell::client::xdg_surface::XdgSurface;
use wayland_protocols::xdg::shell::client::xdg_toplevel;
use wayland_protocols::xdg::shell::client::xdg_toplevel::XdgToplevel;
use wayland_protocols::xdg::shell::client::xdg_wm_base;
use wayland_protocols::xdg::shell::client::xdg_wm_base::XdgWmBase;
use wayland_protocols::wp::text_input::zv3::client::zwp_text_input_manager_v3::ZwpTextInputManagerV3;
use wayland_protocols::wp::text_input::zv3::client::zwp_text_input_v3;
use wayland_protocols::wp::text_input::zv3::client::zwp_text_input_v3::ZwpTextInputV3;
use xkbcommon::xkb;

#[allow(dead_code)]
#[path = "../src/bench/guest_ram.rs"]
mod guest_ram;

#[path = "support/h264.rs"]
mod h264;

const TIMEOUT: Duration = Duration::from_secs(30);

const FLAG_BUFFER: u16 = 1;
const FLAG_FULL: u16 = 2;
const FLAG_SCROLL: u16 = 4;
const FLAG_HASH: u16 = 8;
const FLAG_GROUPED: u16 = 16;
const FLAG_HIDDEN: u16 = 32;

const ENCODING_ZSTD: u8 = 1;
const ENCODING_PAGES: u8 = 2;
const ENCODING_VIDEO: u8 = 3;
const RELEASED: u8 = 0x11;

const BTN_LEFT: u32 = 0x110;
const KEY_2: u32 = 3;
const KEY_A: u32 = 30;
const KEY_LEFTSHIFT: u32 = 42;
const KEY_LEFTALT: u32 = 56;
const KEY_CAPSLOCK: u32 = 58;
const KEY_NUMLOCK: u32 = 69;
const KEY_KP7: u32 = 71;
const KEY_RIGHTALT: u32 = 100;

const MOD_SHIFT: u8 = 1 << 0;
const MOD_CTRL: u8 = 1 << 1;
const MOD_ALT: u8 = 1 << 2;
const MOD_CAPS: u8 = 1 << 4;
const MOD_NUM: u8 = 1 << 5;
/// Alt in wl_keyboard's modifier masks: Mod1, whose bit every keymap shares.
const HELD_ALT: u32 = 1 << 3;
/// Caps Lock and Num Lock there: Lock and Mod2.
const LOCKED_CAPS: u32 = 1 << 1;
const LOCKED_NUM: u32 = 1 << 4;

fn wait_for(what: &str, mut f: impl FnMut() -> bool) {
    let deadline = Instant::now() + TIMEOUT;
    while !f() {
        assert!(Instant::now() < deadline, "timed out waiting for {what}");
        std::thread::sleep(Duration::from_millis(10));
    }
}

struct Compositor {
    child: Child,
    dir: PathBuf,
    log: Arc<Mutex<Vec<String>>>,
}

/// A fresh directory for one test's files.
fn test_dir(name: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!("pnc-{}-{name}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).unwrap();
    std::fs::set_permissions(&dir, std::fs::Permissions::from_mode(0o700)).unwrap();
    dir
}

impl Compositor {
    fn start(name: &str) -> Self {
        Self::start_with(name, |_| {})
    }

    /// Starts a compositor whose environment `env` adjusts.
    fn start_with(name: &str, env: impl FnOnce(&mut Command)) -> Self {
        let dir = test_dir(name);
        let mut cmd = Command::new(env!("CARGO_BIN_EXE_pocketnix-compositor"));
        cmd.arg("--gui-socket")
            .arg(dir.join("gui.sock"))
            .args(["--wayland-display", "wl-test", "--log-hashes"])
            .env("XDG_RUNTIME_DIR", &dir)
            .env("RUST_LOG", "info")
            .env_remove("POCKETNIX_TAB")
            .stderr(Stdio::piped());
        env(&mut cmd);
        let mut child = cmd.spawn().unwrap();
        let log = Arc::new(Mutex::new(Vec::new()));
        let stderr = child.stderr.take().unwrap();
        let lines = log.clone();
        std::thread::spawn(move || {
            for line in BufReader::new(stderr).lines().map_while(Result::ok) {
                eprintln!("compositor: {line}");
                lines.lock().unwrap().push(line);
            }
        });
        let c = Compositor { child, dir, log };
        wait_for("the compositor's sockets", || {
            c.dir.join("gui.sock").exists() && c.dir.join("wl-test").exists()
        });
        c
    }

    fn gui_socket(&self) -> PathBuf {
        self.dir.join("gui.sock")
    }

    fn wayland_socket(&self) -> PathBuf {
        self.dir.join("wl-test")
    }

    /// The `--log-hashes` line for a commit, waiting for it to arrive.
    fn logged_hash(&self, surface: u32, seq: u32) -> String {
        let prefix = format!("hash surface={surface} seq={seq} ");
        let mut found = None;
        wait_for("the compositor's hash line", || {
            found = self.log.lock().unwrap().iter().find_map(|l| l.strip_prefix(&prefix).map(str::to_owned));
            found.is_some()
        });
        found.unwrap()
    }
}

impl Drop for Compositor {
    fn drop(&mut self) {
        let _ = self.child.kill();
        let _ = self.child.wait();
        let _ = std::fs::remove_dir_all(&self.dir);
    }
}

/// The spec's content hash.
fn content_hash(bytes: &[u8]) -> u64 {
    let mut h: u64 = 0xcbf2_9ce4_8422_2325;
    let (chunks, remainder) = bytes.as_chunks::<8>();
    for c in chunks {
        h = (h ^ u64::from_le_bytes(*c))
            .wrapping_mul(0x0100_0000_01b3)
            .rotate_left(29);
    }
    for b in remainder {
        h = (h ^ *b as u64).wrapping_mul(0x0100_0000_01b3);
    }
    h
}

#[derive(Clone, Debug)]
struct Commit {
    flags: u16,
    surface: u32,
    window: u32,
    seq: u32,
    z: u16,
    x: i32,
    y: i32,
    dst_width: u32,
    dst_height: u32,
    width: u32,
    height: u32,
    scroll: i32,
    rects: Vec<[u32; 4]>,
    hash: u64,
    encoding: u8,
    format: u8,
    transform: u8,
}

#[derive(Debug)]
enum Msg {
    Json(Value),
    Commit(Commit),
    /// An ICON frame, kept in `App::icons`.
    Icon,
}

/// A surface's reference copy, as the app keeps it.
struct Layer {
    width: u32,
    height: u32,
    pixels: Vec<u8>,
}

/// The app's side of a GUI connection.
struct App {
    stream: UnixStream,
    layers: HashMap<u32, Layer>,
    /// Each shown surface's last commit, which places it.
    placed: HashMap<u32, Commit>,
    auto_ack: bool,
    hashed: usize,
    /// ICON frames: size, key and PNG.
    icons: Vec<(u16, String, Vec<u8>)>,
    /// Guest RAM, when the hello said the app maps it.
    guest_ram: Option<guest_ram::GuestRam>,
    /// Whether PAGES commits are RELEASEd once copied; otherwise their seqs pile up in `lent`.
    release: bool,
    lent: Vec<u32>,
    /// What the hello offered of video: `videoSurfaces`, 0 for none.
    video_limit: usize,
    /// Surfaces in video, by the spec's meaning, with their units so far: FULL, and the unit.
    in_video: HashMap<u32, Vec<(bool, Vec<u8>)>>,
    video_commits: usize,
    /// Surfaces removed and not announced again: a commit for one is fatal to the app.
    gone: std::collections::HashSet<u32>,
}

fn be32(b: &[u8], at: usize) -> u32 {
    u32::from_be_bytes(b[at..at + 4].try_into().unwrap())
}

impl App {
    fn connect(compositor: &Compositor) -> Self {
        Self::over(UnixStream::connect(compositor.gui_socket()).unwrap(), None)
    }

    /// Connects as an app that maps `ram`, so big commits may come as PAGES.
    fn connect_with_guest_ram(compositor: &Compositor, ram: guest_ram::GuestRam) -> Self {
        Self::over(UnixStream::connect(compositor.gui_socket()).unwrap(), Some(ram))
    }

    /// Speaks the app's side on `stream`, starting with its hello.
    fn over(stream: UnixStream, guest_ram: Option<guest_ram::GuestRam>) -> Self {
        stream.set_read_timeout(Some(TIMEOUT)).unwrap();
        let mut app = App {
            stream,
            layers: HashMap::new(),
            placed: HashMap::new(),
            auto_ack: false,
            hashed: 0,
            icons: Vec::new(),
            release: true,
            lent: Vec::new(),
            guest_ram: None,
            video_limit: 0,
            in_video: HashMap::new(),
            video_commits: 0,
            gone: Default::default(),
        };
        let mut hello = json!({"type": "hello", "version": 2, "minVersion": 2, "app": "test", "hashes": true});
        if guest_ram.is_some() {
            hello["guestRam"] = json!(true);
        }
        app.guest_ram = guest_ram;
        app.send_json(hello);
        app
    }

    /// Connects with a hello of `fields` and no hashes, showing what comes, and waits for `ready`.
    /// A VIDEO commit it hasn't offered, or that breaks the spec's rules, panics in `commit`.
    fn connect_with_hello(compositor: &Compositor, fields: Value) -> Self {
        let stream = UnixStream::connect(compositor.gui_socket()).unwrap();
        stream.set_read_timeout(Some(TIMEOUT)).unwrap();
        let mut hello = json!({"type": "hello", "version": 2, "minVersion": 2, "app": "test"});
        hello.as_object_mut().unwrap().extend(fields.as_object().unwrap().clone());
        let offered = hello["videoCodecs"].as_array().is_some_and(|c| c.contains(&json!("h264")));
        let mut app = App {
            stream,
            layers: HashMap::new(),
            placed: HashMap::new(),
            auto_ack: true,
            hashed: 0,
            icons: Vec::new(),
            release: true,
            lent: Vec::new(),
            guest_ram: None,
            video_limit: if offered { hello["videoSurfaces"].as_u64().unwrap_or(0) as usize } else { 0 },
            in_video: HashMap::new(),
            video_commits: 0,
            gone: Default::default(),
        };
        app.send_json(hello);
        app.wait_json("ready");
        app.send_json(json!({"type": "output", "width": 800, "height": 600, "scale": 1.0, "refresh": 60000}));
        app
    }

    /// Connects offering H.264 for `surfaces` surfaces at once.
    fn connect_video(compositor: &Compositor, surfaces: usize) -> Self {
        Self::connect_with_hello(compositor, json!({"videoCodecs": ["h264"], "videoSurfaces": surfaces}))
    }

    fn show(&mut self, window: u32, visible: bool) {
        self.send_json(json!({"type": "window", "id": window, "width": 0, "height": 0, "scale": 1.0, "focused": true, "visible": visible}));
    }

    fn key(&mut self, window: u32, key: u32, pressed: bool) {
        self.send_binary(0x30, &[&window.to_be_bytes(), &key.to_be_bytes(), &[pressed as u8]]);
    }

    fn modifiers(&mut self, window: u32, mods: u8) {
        self.send_binary(0x31, &[&window.to_be_bytes(), &[mods]]);
    }

    fn motion(&mut self, window: u32, x: f32, y: f32) {
        self.send_binary(0x20, &[&window.to_be_bytes(), &f(x), &f(y)]);
    }

    fn left_button(&mut self, window: u32, x: f32, y: f32, pressed: bool) {
        self.send_binary(0x21, &[&window.to_be_bytes(), &f(x), &f(y), &BTN_LEFT.to_be_bytes(), &[pressed as u8]]);
    }

    fn pointer_leave(&mut self, window: u32) {
        self.send_binary(0x23, &[&window.to_be_bytes()]);
    }

    fn touch_down(&mut self, window: u32, id: u32, x: f32, y: f32) {
        self.send_binary(0x40, &[&window.to_be_bytes(), &id.to_be_bytes(), &f(x), &f(y)]);
        self.send_binary(0x44, &[&window.to_be_bytes()]);
    }

    fn touch_motion(&mut self, window: u32, id: u32, x: f32, y: f32) {
        self.send_binary(0x42, &[&window.to_be_bytes(), &id.to_be_bytes(), &f(x), &f(y)]);
        self.send_binary(0x44, &[&window.to_be_bytes()]);
    }

    fn touch_up(&mut self, window: u32, id: u32) {
        self.send_binary(0x41, &[&window.to_be_bytes(), &id.to_be_bytes()]);
        self.send_binary(0x44, &[&window.to_be_bytes()]);
    }

    fn text(&mut self, window: u32, text: &str) {
        self.send_json(json!({"type": "text", "window": window, "text": text}));
    }

    fn keyboard_layout(&mut self, layout: &str) {
        self.keyboard_variant(layout, "");
    }

    fn keyboard_variant(&mut self, layout: &str, variant: &str) {
        self.send_json(json!({"type": "keyboard-layout", "layout": layout, "variant": variant}));
    }

    /// Hands back every PAGES commit's slot kept so far.
    fn release_lent(&mut self) {
        for seq in std::mem::take(&mut self.lent) {
            self.send_binary(RELEASED, &[&seq.to_be_bytes()]);
        }
    }

    /// Hands one end of a socket pair over on the GUI socket with `message`,
    /// as the agent does, and returns the other.
    fn hand_over(compositor: &Compositor, message: &[u8]) -> UnixStream {
        let agent = UnixStream::connect(compositor.gui_socket()).unwrap();
        let (stream, theirs) = UnixStream::pair().unwrap();
        let mut iov = libc::iovec { iov_base: message.as_ptr().cast_mut().cast(), iov_len: message.len() };
        let mut control = [0u64; 4];
        // SAFETY: an all-zero msghdr is a valid empty one; the CMSG_* macros
        // fill in one SCM_RIGHTS header with a descriptor we own, in control.
        let sent = unsafe {
            let mut msg: libc::msghdr = std::mem::zeroed();
            msg.msg_iov = &mut iov;
            msg.msg_iovlen = 1;
            msg.msg_control = control.as_mut_ptr().cast();
            msg.msg_controllen = libc::CMSG_SPACE(4) as _;
            let c = libc::CMSG_FIRSTHDR(&msg);
            (*c).cmsg_level = libc::SOL_SOCKET;
            (*c).cmsg_type = libc::SCM_RIGHTS;
            (*c).cmsg_len = libc::CMSG_LEN(4) as _;
            libc::CMSG_DATA(c).cast::<libc::c_int>().write_unaligned(theirs.as_raw_fd());
            libc::sendmsg(agent.as_raw_fd(), &msg, 0)
        };
        assert_eq!(sent, message.len() as isize, "{}", std::io::Error::last_os_error());
        drop((agent, theirs));
        stream.set_read_timeout(Some(TIMEOUT)).unwrap();
        stream
    }

    /// Connects the way the agent hands a stream over: reads the compositor's
    /// answer to the Hello, returned here, and goes on as the app.
    fn handed_over(compositor: &Compositor) -> (Self, Value) {
        let line = br#"{"app":"test","minVersion":1,"stream":"gui","teleport":"yes","type":"hello","version":1}
"#;
        let mut stream = Self::hand_over(compositor, line);
        let mut answer = Vec::new();
        let mut byte = [0u8];
        while byte != *b"\n" {
            stream.read_exact(&mut byte).unwrap();
            answer.push(byte[0]);
        }
        (Self::over(stream, None), serde_json::from_slice(&answer).unwrap())
    }

    fn send_frame(&mut self, ty: u8, payload: &[u8]) {
        let mut f = vec![ty];
        f.extend_from_slice(&(payload.len() as u32).to_be_bytes());
        f.extend_from_slice(payload);
        self.stream.write_all(&f).unwrap();
    }

    fn send_json(&mut self, v: Value) {
        self.send_frame(0, &serde_json::to_vec(&v).unwrap());
    }

    fn send_binary(&mut self, ty: u8, fields: &[&[u8]]) {
        self.send_frame(ty, &fields.concat());
    }

    fn presented(&mut self, window: u32, seq: u32) {
        self.send_binary(0x10, &[&window.to_be_bytes(), &seq.to_be_bytes()]);
    }

    fn read_frame(&mut self) -> Option<(u8, Vec<u8>)> {
        let mut head = [0u8; 5];
        match self.stream.read_exact(&mut head) {
            Ok(()) => {}
            Err(e) if e.kind() == std::io::ErrorKind::UnexpectedEof => return None,
            Err(e) => panic!("reading the GUI socket: {e}"),
        }
        let len = be32(&head, 1) as usize;
        assert!(len <= 1 << 20, "frame of {len} bytes");
        let mut payload = vec![0; len];
        self.stream.read_exact(&mut payload).unwrap();
        Some((head[0], payload))
    }

    fn next(&mut self) -> Msg {
        loop {
            let (ty, p) = self.read_frame().expect("the compositor closed the connection");
            match ty {
                0x00 => {
                    let v: Value = serde_json::from_slice(&p).unwrap();
                    if v["type"] == "surface-removed" || v["type"] == "toplevel-removed" {
                        let id = v["id"].as_u64().unwrap() as u32;
                        self.in_video.remove(&id);
                        self.gone.insert(id);
                    } else if v["type"] == "surface" {
                        self.gone.remove(&(v["id"].as_u64().unwrap() as u32));
                    }
                    return Msg::Json(v);
                }
                0x01 => return Msg::Commit(self.commit(p)),
                0x02 => panic!("COMMIT_DATA without a COMMIT"),
                0x03 => {
                    let size = u16::from_be_bytes([p[0], p[1]]);
                    let key_len = p[2] as usize;
                    let key = String::from_utf8(p[3..3 + key_len].to_vec()).unwrap();
                    self.icons.push((size, key, p[3 + key_len..].to_vec()));
                    return Msg::Icon;
                }
                _ => {}
            }
        }
    }

    fn commit(&mut self, p: Vec<u8>) -> Commit {
        let header = u16::from_be_bytes([p[0], p[1]]) as usize;
        let rect_count = be32(&p, 68) as usize;
        let data_len = be32(&p, 72) as usize;
        let c = Commit {
            flags: u16::from_be_bytes([p[2], p[3]]),
            surface: be32(&p, 4),
            window: be32(&p, 8),
            seq: be32(&p, 12),
            z: u16::from_be_bytes([p[16], p[17]]),
            x: be32(&p, 24) as i32,
            y: be32(&p, 28) as i32,
            dst_width: be32(&p, 32),
            dst_height: be32(&p, 36),
            width: be32(&p, 40),
            height: be32(&p, 44),
            scroll: be32(&p, 64) as i32,
            rects: (0..rect_count)
                .map(|i| {
                    let at = header + 16 * i;
                    [be32(&p, at), be32(&p, at + 4), be32(&p, at + 8), be32(&p, at + 12)]
                })
                .collect(),
            hash: u64::from_be_bytes(p[80..88].try_into().unwrap()),
            encoding: p[19],
            format: p[18],
            transform: p[20],
        };
        let mut raw = p[header + 16 * rect_count..].to_vec();
        while raw.len() < data_len {
            let (ty, more) = self.read_frame().expect("EOF inside a commit");
            assert_eq!(ty, 0x02, "a commit's frames must be consecutive");
            assert_eq!(be32(&more, 0), c.seq);
            raw.extend_from_slice(&more[4..]);
        }
        assert_eq!(raw.len(), data_len);
        assert!(!self.gone.contains(&c.surface), "seq {} for removed surface {}", c.seq, c.surface);

        if c.flags & FLAG_HIDDEN != 0 {
            self.layers.remove(&c.surface);
            self.in_video.remove(&c.surface);
            self.placed.remove(&c.surface);
        } else {
            self.placed.insert(c.surface, c.clone());
        }
        if c.flags & FLAG_BUFFER != 0 && c.encoding == ENCODING_VIDEO {
            self.video_commit(&c, raw);
        } else if c.flags & FLAG_BUFFER != 0 {
            let left_video = self.in_video.remove(&c.surface).is_some();
            assert!(!left_video || c.flags & FLAG_FULL != 0, "a non-FULL pixel commit right after VIDEO: seq {}", c.seq);
            let expected: u32 = c.rects.iter().map(|r| r[2] * r[3] * 4).sum();
            let data = match c.encoding {
                ENCODING_ZSTD => zstd::stream::decode_all(&raw[..]).unwrap(),
                ENCODING_PAGES => {
                    let ram = self.guest_ram.as_ref().expect("PAGES to an app that doesn't map guest RAM");
                    let mut data = Vec::new();
                    ram.gather(&raw, expected as usize, &mut data).unwrap();
                    if self.release {
                        self.send_binary(RELEASED, &[&c.seq.to_be_bytes()]);
                    } else {
                        self.lent.push(c.seq);
                    }
                    data
                }
                _ => raw,
            };
            assert_eq!(data.len(), expected as usize, "decoded size of seq {}", c.seq);
            if c.flags & FLAG_FULL != 0 {
                assert_eq!(c.rects, vec![[0, 0, c.width, c.height]]);
                self.layers.insert(
                    c.surface,
                    Layer {
                        width: c.width,
                        height: c.height,
                        pixels: data,
                    },
                );
            } else {
                let layer = self.layers.get_mut(&c.surface).expect("a patch for a surface without content");
                assert_eq!((layer.width, layer.height), (c.width, c.height));
                let row = layer.width as usize * 4;
                if c.flags & FLAG_SCROLL != 0 {
                    let old = layer.pixels.clone();
                    for y in 0..layer.height as i64 {
                        let sy = y + c.scroll as i64;
                        if (0..layer.height as i64).contains(&sy) {
                            layer.pixels[y as usize * row..(y as usize + 1) * row]
                                .copy_from_slice(&old[sy as usize * row..(sy as usize + 1) * row]);
                        }
                    }
                }
                let mut at = 0;
                for [x, y, w, h] in &c.rects {
                    for yy in *y..y + h {
                        let start = yy as usize * row + *x as usize * 4;
                        let n = *w as usize * 4;
                        layer.pixels[start..start + n].copy_from_slice(&data[at..at + n]);
                        at += n;
                    }
                }
            }
            if c.flags & FLAG_HASH != 0 {
                let layer = &self.layers[&c.surface];
                assert_eq!(content_hash(&layer.pixels), c.hash, "content hash of seq {}", c.seq);
                self.hashed += 1;
            }
        }
        if self.auto_ack && c.flags & FLAG_GROUPED == 0 {
            self.presented(c.window, c.seq);
        }
        c
    }

    /// The size of the surface `window` shows at `x`, `y`, window pixels.
    fn shown_at(&self, window: u32, x: i32, y: i32) -> Option<(u32, u32)> {
        let covers = |c: &&Commit| {
            c.window == window
                && (c.x..c.x + c.dst_width as i32).contains(&x)
                && (c.y..c.y + c.dst_height as i32).contains(&y)
        };
        self.placed.values().filter(covers).max_by_key(|c| c.z).map(|c| (c.dst_width, c.dst_height))
    }

    /// A VIDEO commit, checked as the spec has the app check it. It leaves no reference copy.
    fn video_commit(&mut self, c: &Commit, unit: Vec<u8>) {
        assert!(self.video_limit > 0, "VIDEO to an app that didn't offer it");
        assert_eq!(c.format, 2, "a VIDEO commit's format");
        assert_eq!(c.rects, vec![[0, 0, c.width, c.height]], "a VIDEO commit's rect");
        assert_eq!(c.flags & (FLAG_SCROLL | FLAG_HASH), 0, "SCROLL or HASH on VIDEO");
        assert!(!unit.is_empty() && unit.len() <= 16 << 20, "a unit of {} bytes", unit.len());
        let full = c.flags & FLAG_FULL != 0;
        assert!(self.in_video.contains_key(&c.surface) || full, "a surface's first VIDEO isn't FULL: seq {}", c.seq);
        if let Err(why) = h264::check_unit(&unit, full, c.width, c.height) {
            panic!("seq {}: {why}", c.seq);
        }
        self.layers.remove(&c.surface);
        self.in_video.entry(c.surface).or_default().push((full, unit));
        self.video_commits += 1;
        assert!(self.in_video.len() <= self.video_limit, "{} surfaces in video", self.in_video.len());
    }

    fn wait<T>(&mut self, what: &str, mut f: impl FnMut(&Msg) -> Option<T>) -> T {
        let deadline = Instant::now() + TIMEOUT;
        loop {
            assert!(Instant::now() < deadline, "timed out waiting for {what}");
            let msg = self.next();
            if let Some(t) = f(&msg) {
                return t;
            }
        }
    }

    /// The next JSON message of type `ty` that `f` accepts.
    fn wait_json_where(&mut self, ty: &str, f: impl Fn(&Value) -> bool) -> Value {
        self.wait(ty, |m| match m {
            Msg::Json(v) if v["type"] == ty && f(v) => Some(v.clone()),
            _ => None,
        })
    }

    /// The PNG answering an `icon` request for `key` at `size`.
    fn icon(&mut self, key: &str, size: u16) -> Vec<u8> {
        self.send_json(json!({"type": "icon", "icon": key, "size": size}));
        let deadline = Instant::now() + TIMEOUT;
        loop {
            if let Some(i) = self.icons.iter().position(|(s, k, _)| *s == size && k == key) {
                return self.icons.remove(i).2;
            }
            assert!(Instant::now() < deadline, "timed out waiting for icon {key}");
            let _ = self.next();
        }
    }

    /// Returns once the compositor has handled every message sent before:
    /// it handles them in order, and answers an icon request.
    fn sync(&mut self) {
        self.icon("sync", 16);
    }

    fn wait_json(&mut self, ty: &str) -> Value {
        self.wait(ty, |m| match m {
            Msg::Json(v) if v["type"] == ty => Some(v.clone()),
            _ => None,
        })
    }

    fn wait_commit(&mut self, what: &str, f: impl Fn(&Commit) -> bool) -> Commit {
        self.wait(what, |m| match m {
            Msg::Commit(c) if f(c) => Some(c.clone()),
            _ => None,
        })
    }
}

#[derive(Default)]
struct Wl {
    configure: Option<u32>,
    bounds: Option<(i32, i32)>,
    /// Each dialog's last configure it hasn't acked.
    dialog_configure: HashMap<XdgSurface, u32>,
    dialog_bounds: Option<(i32, i32)>,
    /// The size in every configure a dialog got, in order.
    dialog_sizes: Vec<(i32, i32)>,
    /// The surface the pointer last entered and the one with keyboard focus.
    pointer_surface: Option<WlSurface>,
    keyboard_surface: Option<WlSurface>,
    popup_configure: Option<u32>,
    /// The popup's last configure: x, y, width, height.
    popup_geometry: Option<(i32, i32, i32, i32)>,
    size: (i32, i32),
    states: Vec<u32>,
    frames: u32,
    pointer: Vec<String>,
    keys: Vec<(u32, u32)>,
    mods_depressed: u32,
    mods_locked: u32,
    group: u32,
    keyboard_focus: bool,
    /// Every keymap the keyboard was sent, in order.
    keymaps: Vec<String>,
    /// Key presses, with what was in effect: key, keymap index, depressed
    /// and locked modifiers, group.
    presses: Vec<(u32, usize, u32, u32, u32)>,
    has_touch: bool,
    /// wl_touch events: "down <id> <x> <y>", "motion …", "up <id>", "frame", "cancel".
    touch: Vec<String>,
    /// The surface each `down` went to, in order.
    touch_surfaces: Vec<WlSurface>,
    touch_serials: Vec<u32>,
    /// wl_data_device's and the drag's wl_data_source's events, by name.
    dnd: Vec<&'static str>,
    drag_offer: Option<WlDataOffer>,
    popup_done: bool,
    /// The surface the text input last entered, and its events.
    ti_entered: Option<WlSurface>,
    /// The pings so far, when it doesn't answer them.
    unanswered: Option<Vec<u32>>,
    ti: Vec<String>,
}

/// A Wayland client drawing known pixels with known damage.
struct Pattern {
    conn: Connection,
    queue: EventQueue<Wl>,
    state: Wl,
    qh: QueueHandle<Wl>,
    globals: Vec<String>,
    registry: wayland_client::globals::GlobalList,
    compositor: WlCompositor,
    shm: WlShm,
    wm_base: XdgWmBase,
    surface: WlSurface,
    xdg_surface: XdgSurface,
    toplevel: XdgToplevel,
    file: std::fs::File,
    buffers: Vec<WlBuffer>,
    next: usize,
    width: i32,
    height: i32,
    seat: WlSeat,
    /// The last popup `popup_from` opened.
    popup_surface: Option<WlSurface>,
}

impl Pattern {
    fn connect(compositor: &Compositor, width: i32, height: i32) -> Self {
        Self::connect_as(compositor, width, height, wl_shm::Format::Argb8888)
    }

    /// `connect`, with buffers of `format`.
    fn connect_as(compositor: &Compositor, width: i32, height: i32, format: wl_shm::Format) -> Self {
        Self::connect_after(compositor, width, height, format, |_| {})
    }

    /// `connect_as`, with `ask` run on the toplevel before its first commit.
    fn connect_after(compositor: &Compositor, width: i32, height: i32, format: wl_shm::Format, ask: impl FnOnce(&XdgToplevel)) -> Self {
        let conn = Connection::from_socket(UnixStream::connect(compositor.wayland_socket()).unwrap()).unwrap();
        let (globals, queue) = registry_queue_init::<Wl>(&conn).unwrap();
        let qh = queue.handle();
        let compositor: WlCompositor = globals.bind(&qh, 4..=6, ()).unwrap();
        let shm: WlShm = globals.bind(&qh, 1..=1, ()).unwrap();
        let wm_base: XdgWmBase = globals.bind(&qh, 1..=6, ()).unwrap();
        let seat: WlSeat = globals.bind(&qh, 1..=7, ()).unwrap();
        let names = globals.contents().with_list(|list| list.iter().map(|g| g.interface.clone()).collect());

        // SAFETY: memfd_create with a valid C string.
        let fd = unsafe { libc::memfd_create(c"pattern".as_ptr(), libc::MFD_CLOEXEC) };
        assert!(fd >= 0);
        // SAFETY: a fresh descriptor we own.
        let file = std::fs::File::from(unsafe { OwnedFd::from_raw_fd(fd) });
        let size = (width * height * 4) as u64;
        file.set_len(2 * size).unwrap();
        let pool: WlShmPool = shm.create_pool(file.as_fd(), 2 * size as i32, &qh, ());
        let buffers = (0..2)
            .map(|i| pool.create_buffer(i * size as i32, width, height, width * 4, format, &qh, ()))
            .collect();

        let surface = compositor.create_surface(&qh, ());
        let xdg_surface = wm_base.get_xdg_surface(&surface, &qh, ());
        let toplevel = xdg_surface.get_toplevel(&qh, ());
        toplevel.set_title("pattern".into());
        let main = toplevel.clone();
        toplevel.set_app_id("test.pattern".into());
        ask(&toplevel);
        surface.commit();
        let mut p = Pattern {
            conn,
            queue,
            state: Wl::default(),
            qh,
            globals: names,
            registry: globals,
            compositor,
            shm,
            wm_base,
            surface,
            xdg_surface,
            toplevel: main,
            file,
            buffers,
            next: 0,
            width,
            height,
            seat,
            popup_surface: None,
        };
        p.dispatch_until("the initial configure", |s| s.configure.is_some());
        p
    }

    fn dispatch_until(&mut self, what: &str, f: impl Fn(&Wl) -> bool) {
        let deadline = Instant::now() + TIMEOUT;
        while !f(&self.state) {
            assert!(Instant::now() < deadline, "timed out waiting for {what}");
            self.queue.roundtrip(&mut self.state).unwrap();
            std::thread::sleep(Duration::from_millis(5));
        }
    }

    fn ack(&mut self) {
        if let Some(serial) = self.state.configure.take() {
            self.xdg_surface.ack_configure(serial);
        }
    }

    /// Attaches `pixels` (ARGB8888 rows) with buffer damage `damage` and
    /// commits, optionally asking for a frame callback.
    fn draw(&mut self, pixels: &[u8], damage: [i32; 4], frame: bool) {
        self.ack();
        let size = (self.width * self.height * 4) as u64;
        self.file.write_all_at(pixels, self.next as u64 * size).unwrap();
        self.surface.attach(Some(&self.buffers[self.next]), 0, 0);
        self.next = 1 - self.next;
        self.surface.damage_buffer(damage[0], damage[1], damage[2], damage[3]);
        if frame {
            self.surface.frame(&self.qh, ());
        }
        self.surface.commit();
        self.conn.flush().unwrap();
    }

    /// Opens a popup on the toplevel that wants `size` below and right of
    /// `anchor`, allowing no constraint adjustment, and draws it at the size
    /// it's configured with. Returns that configure's x, y, width, height.
    fn popup(&mut self, anchor: [i32; 4], size: (i32, i32)) -> (i32, i32, i32, i32) {
        let parent = self.xdg_surface.clone();
        self.popup_from(&parent, anchor, size)
    }

    /// `popup`, opened from `parent`.
    fn popup_from(&mut self, parent: &XdgSurface, anchor: [i32; 4], size: (i32, i32)) -> (i32, i32, i32, i32) {
        let surface = self.compositor.create_surface(&self.qh, ());
        let xdg_surface = self.wm_base.get_xdg_surface(&surface, &self.qh, 1u32);
        let positioner = self.wm_base.create_positioner(&self.qh, ());
        positioner.set_size(size.0, size.1);
        positioner.set_anchor_rect(anchor[0], anchor[1], anchor[2], anchor[3]);
        positioner.set_anchor(xdg_positioner::Anchor::BottomRight);
        positioner.set_gravity(xdg_positioner::Gravity::BottomRight);
        xdg_surface.get_popup(Some(parent), &positioner, &self.qh, ());
        surface.commit();
        self.dispatch_until("the popup's configure", |s| s.popup_configure.is_some());
        xdg_surface.ack_configure(self.state.popup_configure.take().unwrap());
        let geometry = self.state.popup_geometry.unwrap();
        let (w, h) = (geometry.2, geometry.3);

        let buffer = self.one_buffer(w, h, 7);
        surface.attach(Some(&buffer), 0, 0);
        surface.damage_buffer(0, 0, w, h);
        surface.commit();
        self.conn.flush().unwrap();
        self.popup_surface = Some(surface);
        geometry
    }

    /// A buffer of its own, with pattern `seed`.
    fn one_buffer(&self, w: i32, h: i32, seed: u32) -> WlBuffer {
        // SAFETY: memfd_create with a valid C string.
        let fd = unsafe { libc::memfd_create(c"buffer".as_ptr(), libc::MFD_CLOEXEC) };
        assert!(fd >= 0);
        // SAFETY: a fresh descriptor we own.
        let file = std::fs::File::from(unsafe { OwnedFd::from_raw_fd(fd) });
        file.write_all_at(&pattern(w, h, seed), 0).unwrap();
        let pool = self.shm.create_pool(file.as_fd(), w * h * 4, &self.qh, ());
        pool.create_buffer(0, w, h, w * 4, wl_shm::Format::Argb8888, &self.qh, ())
    }

    /// A desynchronized subsurface of `parent` at `at`, drawn `w` × `h`: it shows, and moves in
    /// the stack, when `parent` next commits.
    fn subsurface(&mut self, parent: &WlSurface, at: (i32, i32), w: i32, h: i32) -> (WlSurface, WlSubsurface) {
        let subcompositor: WlSubcompositor = self.registry.bind(&self.qh, 1..=1, ()).unwrap();
        let surface = self.compositor.create_surface(&self.qh, ());
        let subsurface = subcompositor.get_subsurface(&surface, parent, &self.qh, ());
        subsurface.set_position(at.0, at.1);
        subsurface.set_desync();
        let buffer = self.one_buffer(w, h, 7);
        surface.attach(Some(&buffer), 0, 0);
        surface.damage_buffer(0, 0, w, h);
        surface.commit();
        (surface, subsurface)
    }

    fn text_input(&mut self) -> ZwpTextInputV3 {
        let manager: ZwpTextInputManagerV3 = self.registry.bind(&self.qh, 1..=1, ()).unwrap();
        manager.get_text_input(&self.seat, &self.qh, ())
    }

    fn roundtrip(&mut self) {
        self.queue.roundtrip(&mut self.state).unwrap();
    }

    /// A toplevel with this one as its parent, drawn `w` × `h` with
    /// pattern `seed` once configured.
    fn dialog(&mut self, parent: &XdgToplevel, w: i32, h: i32, seed: u32) -> Dialog {
        let surface = self.compositor.create_surface(&self.qh, ());
        let xdg_surface = self.wm_base.get_xdg_surface(&surface, &self.qh, Tag);
        let toplevel = xdg_surface.get_toplevel(&self.qh, Tag);
        toplevel.set_parent(Some(parent));
        toplevel.set_app_id("test.pattern".into());
        surface.commit();
        self.dispatch_until("the dialog's configure", |s| s.dialog_configure.contains_key(&xdg_surface));
        let dialog = Dialog { surface, xdg_surface, toplevel };
        self.draw_dialog(&dialog, w, h, seed);
        dialog
    }

    /// Acks `dialog`'s last configure, if it hasn't, and draws it `w` × `h`
    /// with pattern `seed`.
    fn draw_dialog(&mut self, dialog: &Dialog, w: i32, h: i32, seed: u32) {
        if let Some(serial) = self.state.dialog_configure.remove(&dialog.xdg_surface) {
            dialog.xdg_surface.ack_configure(serial);
        }
        // SAFETY: memfd_create with a valid C string.
        let fd = unsafe { libc::memfd_create(c"dialog".as_ptr(), libc::MFD_CLOEXEC) };
        assert!(fd >= 0);
        // SAFETY: a fresh descriptor we own.
        let file = std::fs::File::from(unsafe { OwnedFd::from_raw_fd(fd) });
        file.write_all_at(&pattern(w, h, seed), 0).unwrap();
        let pool = self.shm.create_pool(file.as_fd(), w * h * 4, &self.qh, ());
        let buffer = pool.create_buffer(0, w, h, w * 4, wl_shm::Format::Argb8888, &self.qh, ());
        dialog.surface.attach(Some(&buffer), 0, 0);
        dialog.surface.damage_buffer(0, 0, w, h);
        dialog.surface.commit();
        self.conn.flush().unwrap();
    }
}

/// User data marking a dialog's objects.
struct Tag;

struct Dialog {
    surface: WlSurface,
    xdg_surface: XdgSurface,
    toplevel: XdgToplevel,
}

/// The wire's RGBA for ARGB8888 rows.
fn to_rgba(argb: &[u8]) -> Vec<u8> {
    argb.chunks(4).flat_map(|p| [p[2], p[1], p[0], p[3]]).collect()
}

fn pattern(width: i32, height: i32, seed: u32) -> Vec<u8> {
    let mut out = Vec::with_capacity((width * height * 4) as usize);
    for y in 0..height as u32 {
        for x in 0..width as u32 {
            let v = (y + seed).wrapping_mul(2654435761) ^ x.wrapping_mul(40503);
            out.extend_from_slice(&[v as u8, (v >> 8) as u8, (v >> 16) as u8, 0xff]);
        }
    }
    out
}

#[test]
fn a_client_window_reaches_the_app_with_matching_pixels() {
    let compositor = Compositor::start("pattern");
    let mut app = App::connect(&compositor);
    let hello = app.wait_json("hello");
    assert_eq!(hello["version"], 2);
    let instance = hello["instance"].as_str().unwrap().to_owned();
    assert!(!instance.is_empty());
    app.wait_json("ready");
    app.send_json(json!({"type": "output", "width": 800, "height": 600, "scale": 2.0, "refresh": 60000}));

    // The output message must land before the toplevel's first configure.
    app.sync();
    let (w, h) = (200, 100);
    let mut client = Pattern::connect(&compositor, w, h);
    assert_eq!(client.state.size, (400, 300), "the first configure fills the output");

    let mut content = pattern(w, h, 0);
    client.draw(&content, [0, 0, w, h], false);
    let toplevel = app.wait_json("toplevel");
    assert_eq!(toplevel["appId"], "test.pattern");
    assert_eq!(toplevel["title"], "pattern");
    assert_eq!((toplevel["width"].as_i64(), toplevel["height"].as_i64()), (Some(400), Some(200)));
    let window = toplevel["id"].as_u64().unwrap() as u32;
    let surface = app.wait_json("surface");
    assert_eq!(surface["role"], "toplevel");
    assert_eq!(surface["window"], window);
    let full = app.wait_commit("the first commit", |c| c.surface == window);
    assert_eq!(full.flags & (FLAG_BUFFER | FLAG_FULL | FLAG_HASH), FLAG_BUFFER | FLAG_FULL | FLAG_HASH);
    assert_eq!((full.x, full.y, full.dst_width, full.dst_height), (0, 0, 400, 200));
    assert_eq!(app.layers[&window].pixels, to_rgba(&content));
    assert_eq!(compositor.logged_hash(window, full.seq), format!("{w}x{h} {:016x}", full.hash));

    // A small change sends only its rect.
    for y in 20..25 {
        for x in 30..40 {
            content[((y * w + x) * 4) as usize] ^= 0x5a;
        }
    }
    client.draw(&content, [30, 20, 10, 5], false);
    let patch = app.wait_commit("a patch", |c| c.surface == window);
    assert_eq!(patch.flags & (FLAG_BUFFER | FLAG_FULL), FLAG_BUFFER);
    assert_eq!(patch.rects, vec![[30, 20, 10, 5]]);
    assert_eq!(app.layers[&window].pixels, to_rgba(&content));

    // Content moving up by 7 rows comes as a scroll and the new rows.
    let row = (w * 4) as usize;
    let fresh = pattern(w, 7, 1000);
    let mut scrolled = content[7 * row..].to_vec();
    scrolled.extend_from_slice(&fresh);
    client.draw(&scrolled, [0, 0, w, h], false);
    let scroll = app.wait_commit("a scroll", |c| c.surface == window);
    assert_eq!(scroll.flags & (FLAG_BUFFER | FLAG_FULL | FLAG_SCROLL), FLAG_BUFFER | FLAG_SCROLL);
    assert_eq!(scroll.scroll, 7);
    assert_eq!(scroll.rects, vec![[0, (h - 7) as u32, w as u32, 7]]);
    assert_eq!(app.layers[&window].pixels, to_rgba(&scrolled));

    // Frame callbacks wait for the app to present.
    client.draw(&scrolled, [0, 0, 0, 0], true);
    let paced = app.wait_commit("a callback's commit", |c| c.surface == window);
    client.roundtrip();
    std::thread::sleep(Duration::from_millis(100));
    client.roundtrip();
    assert_eq!(client.state.frames, 0, "a frame callback fired before PRESENTED");
    app.presented(window, paced.seq);
    client.dispatch_until("the frame callback", |s| s.frames == 1);

    // Window state: size and focus, then input in window pixels.
    app.send_json(json!({"type": "window", "id": window, "width": 600, "height": 400, "scale": 2.0,
        "focused": true, "visible": true, "maximized": false, "fullscreen": false}));
    client.dispatch_until("the window's configure", |s| s.size == (300, 200) && s.keyboard_focus);
    assert!(client.state.states.contains(&(xdg_toplevel::State::Activated as u32)));

    // A window the app shows keeps frames in flight: this callback needs no PRESENTED.
    client.draw(&scrolled, [0, 0, 0, 0], true);
    client.dispatch_until("a frame callback in flight", |s| s.frames == 2);
    app.send_binary(0x20, &[&window.to_be_bytes(), &100f32.to_be_bytes(), &50f32.to_be_bytes()]);
    app.send_binary(
        0x21,
        &[&window.to_be_bytes(), &100f32.to_be_bytes(), &50f32.to_be_bytes(), &BTN_LEFT.to_be_bytes(), &[1]],
    );
    client.dispatch_until("pointer events", |s| s.pointer.iter().any(|e| e.starts_with("button")));
    assert_eq!(client.state.pointer[0], "enter 50 25");
    assert!(client.state.pointer.contains(&format!("button {BTN_LEFT} 1")));
    // A scroll's axis events come in a frame without a motion, or GTK never scrolls.
    app.send_binary(
        0x22,
        &[&window.to_be_bytes(), &f(100.0), &f(50.0), &[0, 0], &f(0.0), &f(30.0), &0i32.to_be_bytes(), &120i32.to_be_bytes()],
    );
    client.dispatch_until("a scroll", |s| s.pointer.iter().skip_while(|e| !e.starts_with("axis")).any(|e| e == "frame"));
    let p = &client.state.pointer;
    let axis = p.iter().position(|e| e.starts_with("axis")).unwrap();
    let frame_start = p[..axis].iter().rposition(|e| e == "frame").map_or(0, |i| i + 1);
    assert!(!p[frame_start..axis].iter().any(|e| e.starts_with("motion")), "{p:?}");
    assert_eq!(p[axis], "axis 0 15");
    app.send_binary(0x31, &[&window.to_be_bytes(), &[0b10]]);
    client.dispatch_until("ctrl", |s| s.mods_depressed != 0);
    app.send_binary(0x30, &[&window.to_be_bytes(), &KEY_A.to_be_bytes(), &[1]]);
    app.send_binary(0x30, &[&window.to_be_bytes(), &KEY_A.to_be_bytes(), &[0]]);
    client.dispatch_until("a key", |s| s.keys == vec![(KEY_A, 1), (KEY_A, 0)]);

    // A new connection replaces this one and replays the window whole.
    let last_hash = content_hash(&app.layers[&window].pixels);
    let mut second = App::connect(&compositor);
    assert_eq!(second.wait_json("hello")["instance"], instance.as_str());
    assert_eq!(second.wait_json("toplevel")["id"], window);
    let replay = second.wait_commit("the replay", |c| c.surface == window);
    assert_eq!(replay.flags & (FLAG_BUFFER | FLAG_FULL), FLAG_BUFFER | FLAG_FULL);
    assert_eq!(replay.hash, last_hash);
    second.wait_json("ready");
    let deadline = Instant::now() + TIMEOUT;
    while app.read_frame().is_some() {
        assert!(Instant::now() < deadline, "the old connection stayed open");
    }
}

#[test]
fn a_held_frame_callback_waits_for_the_next_connections_replay() {
    let compositor = Compositor::start("held");
    let mut first = App::connect(&compositor);
    first.wait_json("ready");
    first.sync();
    let (w, h) = (64, 48);
    let mut client = Pattern::connect(&compositor, w, h);
    client.draw(&pattern(w, h, 0), [0, 0, w, h], true);
    let window = first.wait_json("toplevel")["id"].as_u64().unwrap() as u32;
    first.wait_commit("the first commit", |c| c.surface == window);
    drop(first);

    let mut second = App::connect(&compositor);
    let replay = second.wait_commit("the replay", |c| c.surface == window);
    assert_eq!(replay.seq, 1, "a connection's seqs start over");
    second.wait_json("ready");
    client.roundtrip();
    assert_eq!(client.state.frames, 0, "a frame callback fired before the replay was presented");
    second.presented(window, replay.seq);
    client.dispatch_until("the frame callback", |s| s.frames == 1);
}

#[test]
fn a_held_frame_callback_fires_when_its_window_goes() {
    let compositor = Compositor::start("held-gone");
    let mut app = App::connect(&compositor);
    app.wait_json("ready");
    app.sync();
    let (w, h) = (64, 48);
    let mut client = Pattern::connect(&compositor, w, h);
    client.draw(&pattern(w, h, 0), [0, 0, w, h], true);
    let window = app.wait_json("toplevel")["id"].as_u64().unwrap() as u32;
    app.wait_commit("the first commit", |c| c.surface == window);
    client.toplevel.destroy();
    client.xdg_surface.destroy();
    client.dispatch_until("the frame callback of a window nothing will present", |s| s.frames == 1);
    app.wait_json_where("toplevel-removed", |v| v["id"] == window);
}

#[test]
fn a_frame_callback_held_while_no_app_is_connected_fires_when_one_finds_its_window_gone() {
    let compositor = Compositor::start("held-gone-away");
    let mut first = App::connect(&compositor);
    first.wait_json("ready");
    first.sync();
    let (w, h) = (64, 48);
    let mut client = Pattern::connect(&compositor, w, h);
    client.draw(&pattern(w, h, 0), [0, 0, w, h], true);
    let window = first.wait_json("toplevel")["id"].as_u64().unwrap() as u32;
    first.wait_commit("the first commit", |c| c.surface == window);
    drop(first);
    wait_for("the compositor to see the app go", || {
        compositor.log.lock().unwrap().iter().any(|l| l.contains("app disconnected"))
    });

    client.toplevel.destroy();
    client.xdg_surface.destroy();
    client.roundtrip();
    assert_eq!(client.state.frames, 0);
    let mut second = App::connect(&compositor);
    second.wait_json("ready");
    client.dispatch_until("the frame callback", |s| s.frames == 1);
}

/// A rate whose frames are further apart than [TIMEOUT]: what it holds back never comes by itself.
const NEVER: &str = "0.01";

/// A compositor that holds an untouched window to `rate`, and an app on a fast display. The client
/// has drawn twice, and waits for its second frame callback though the app showed that frame. The
/// returned time is from before the first one fired.
fn a_held_back_client(name: &str, rate: &str) -> (Compositor, App, Pattern, u32, Instant) {
    let own = test_dir(&format!("{name}-own"));
    let stats = own.join("stats.sock");
    let compositor = Compositor::start_with(name, |c| {
        c.args(["--animation-rate", rate]).arg("--stats-socket").arg(&stats);
        // It watches the app dirs, and a change in this machine's would wake it.
        c.env("HOME", &own).env("XDG_DATA_HOME", &own).env("XDG_DATA_DIRS", &own);
    });
    let mut app = App::connect(&compositor);
    app.wait_json("ready");
    app.send_json(json!({"type": "output", "width": 1000, "height": 2000, "scale": 2.0, "refresh": 120_000}));
    app.sync();
    let (w, h) = (64, 48);
    let mut client = Pattern::connect(&compositor, w, h);
    client.draw(&pattern(w, h, 0), [0, 0, w, h], true);
    let window = app.wait_json("toplevel")["id"].as_u64().unwrap() as u32;
    let first = app.wait_commit("the first frame", |c| c.surface == window);
    let start = Instant::now();
    app.presented(window, first.seq);
    client.dispatch_until("the first frame callback", |s| s.frames == 1);
    client.draw(&pattern(w, h, 1), [0, 0, w, h], true);
    let second = app.wait_commit("the second frame", |c| c.surface == window);
    app.presented(window, second.seq);
    wait_for("the second callback to be held back", || stat(&stats, "callbacksDelayed") == 1);
    client.roundtrip();
    assert_eq!(client.state.frames, 1);
    (compositor, app, client, window, start)
}

#[test]
fn an_untouched_window_is_held_to_the_animation_rate_until_input() {
    let (_compositor, mut app, mut client, window, _) = a_held_back_client("animation-input", NEVER);
    app.send_binary(0x20, &[&window.to_be_bytes(), &f(5.0), &f(5.0)]);
    client.dispatch_until("the frame callback input lets go", |s| s.frames == 2);
}

#[test]
fn a_window_keeps_the_full_rate_while_a_key_is_held() {
    let (_compositor, mut app, mut client, window, _) = a_held_back_client("animation-key", NEVER);
    app.show(window, true);
    client.dispatch_until("the frame callback a window message lets go", |s| s.frames == 2);
    app.send_binary(0x30, &[&window.to_be_bytes(), &KEY_A.to_be_bytes(), &[1]]);
    // Longer than one press alone lifts the limit for.
    let until = Instant::now() + Duration::from_secs(3);
    let mut frames = 2;
    while Instant::now() < until {
        client.draw(&pattern(64, 48, frames), [0, 0, 64, 48], true);
        let c = app.wait_commit("a frame", |c| c.surface == window);
        app.presented(window, c.seq);
        frames += 1;
        client.dispatch_until("a frame callback with the key held", |s| s.frames == frames);
    }
}

#[test]
fn a_frame_held_back_comes_by_itself() {
    let (_compositor, _app, mut client, _, start) = a_held_back_client("animation-timer", "0.1");
    // Nothing wakes the compositor but its own timer: a request would, and it'd fire what's due.
    let backend = client.conn.backend();
    let mut fd = libc::pollfd { fd: backend.poll_fd().as_raw_fd(), events: libc::POLLIN, revents: 0 };
    // SAFETY: one valid pollfd, whose descriptor `backend` keeps open.
    assert_eq!(unsafe { libc::poll(&mut fd, 1, TIMEOUT.as_millis() as i32) }, 1, "no frame callback came");
    assert!(start.elapsed() > Duration::from_secs(9), "the callback came early");
    client.dispatch_until("the frame callback", |s| s.frames == 2);
}

#[test]
fn a_frame_held_back_fires_when_its_window_goes() {
    let (_compositor, mut app, mut client, window, _) = a_held_back_client("animation-gone", NEVER);
    client.toplevel.destroy();
    client.xdg_surface.destroy();
    client.dispatch_until("the frame callback", |s| s.frames == 2);
    app.wait_json_where("toplevel-removed", |v| v["id"] == window);
}

#[test]
fn a_frame_held_back_waits_for_the_next_connections_replay() {
    let (compositor, app, mut client, window, _) = a_held_back_client("animation-reconnect", NEVER);
    drop(app);
    let mut second = App::connect(&compositor);
    let replay = second.wait_commit("the replay", |c| c.surface == window);
    second.wait_json("ready");
    client.roundtrip();
    assert_eq!(client.state.frames, 1, "a frame callback fired before the replay was presented");
    second.presented(window, replay.seq);
    client.dispatch_until("the frame callback", |s| s.frames == 2);
}

#[test]
fn a_buffer_past_the_limits_is_the_clients_protocol_error() {
    let compositor = Compositor::start("too-big");
    let mut app = App::connect(&compositor);
    app.wait_json("ready");
    let (w, h) = (16385, 1);
    let mut client = Pattern::connect(&compositor, w, h);
    client.draw(&pattern(w, h, 0), [0, 0, w, h], false);
    assert!(client.queue.roundtrip(&mut client.state).is_err());
}

/// A counter from the compositor's stats socket.
fn stat(socket: &Path, name: &str) -> u64 {
    let mut line = String::new();
    UnixStream::connect(socket).unwrap().read_to_string(&mut line).unwrap();
    let stats: Value = serde_json::from_str(&line).unwrap();
    stats["counters"][name].as_u64().unwrap_or(0)
}

/// ARGB8888 rows that don't compress.
fn noise(width: i32, height: i32, seed: u64) -> Vec<u8> {
    let mut v = seed.wrapping_mul(0x9E37_79B9_7F4A_7C15) | 1;
    (0..width as u64 * height as u64)
        .flat_map(|_| {
            v ^= v << 13;
            v ^= v >> 7;
            v ^= v << 17;
            (v as u32).to_le_bytes()
        })
        .collect()
}

#[test]
fn backlog_bounded_per_emitter() {
    const MIB: u64 = 1 << 20;
    // 4 MiB a frame on the wire, so `FRAMES` of them are twice `BOUND` and then some.
    const FRAMES: u64 = 20;
    const BOUND: u64 = 32 * MIB;
    let (w, h) = (1024, 1024);
    let frames: Vec<Vec<u8>> = (1..=FRAMES).map(|seed| noise(w, h, seed)).collect();

    let dir = test_dir("backlog-stats");
    let stats = dir.join("stats.sock");
    // Nothing to watch in the data dirs: a change there would wake the compositor too.
    let compositor = Compositor::start_with("backlog", |cmd| {
        cmd.arg("--stats-socket").arg(&stats).env("XDG_DATA_HOME", &dir).env("XDG_DATA_DIRS", &dir);
    });
    wait_for("the stats socket", || stats.exists());
    let mut first = connect_ready(&compositor);
    first.auto_ack = false;
    first.sync();
    let mut client = Pattern::connect(&compositor, w, h);

    // A client that doesn't wait for frame callbacks, an app that stops reading.
    let flood = |client: &mut Pattern, last_frame: bool| {
        let sent = stat(&stats, "bytesSent");
        for (i, frame) in frames.iter().enumerate() {
            client.draw(frame, [0, 0, w, h], last_frame && i + 1 == frames.len());
            client.roundtrip();
        }
        stat(&stats, "bytesSent") - sent
    };
    let sent = flood(&mut client, true);
    assert!(sent < BOUND, "{sent} bytes queued for an app that reads nothing");
    assert!(stat(&stats, "backlogged") > 0);

    // It catches up with no further commit and no message from the app to wake the compositor:
    // what piled up arrives, in fewer commits than frames, with the frame callback asked for meanwhile.
    let last = to_rgba(frames.last().unwrap());
    let window = first.wait_json("toplevel")["id"].as_u64().unwrap() as u32;
    let (mut commits, mut seq) = (0, 0);
    while first.layers.get(&window).is_none_or(|l| l.pixels != last) {
        if let Msg::Commit(c) = first.next()
            && c.surface == window
        {
            commits += 1;
            seq = c.seq;
        }
    }
    assert!(commits < FRAMES, "{commits} commits for {FRAMES} frames");
    first.presented(window, seq);
    client.dispatch_until("the frame callback asked for during the backlog", |s| s.frames == 1);

    // Stalled again: the next connection's emitter takes nothing of its backlog,
    // and gets the replay while the old connection still has queued bytes.
    let sent = flood(&mut client, false);
    assert!(sent < BOUND, "{sent} bytes queued for the same app stalled again");
    let mut second = App::connect(&compositor);
    let replay = second.wait_commit("the replay", |c| c.surface == window);
    assert_eq!(replay.flags & (FLAG_BUFFER | FLAG_FULL), FLAG_BUFFER | FLAG_FULL);
    assert_eq!(second.layers[&window].pixels, last);
    second.wait_json("ready");
    client.draw(frames.last().unwrap(), [0, 0, 1, 1], false);
    let patch = second.wait_commit("a commit relative to the replay", |c| c.surface == window);
    assert_eq!(patch.flags & FLAG_FULL, 0);

    // This emitter has a bound of its own.
    let sent = flood(&mut client, false);
    assert!(sent < BOUND, "{sent} bytes queued for the second app");
    let _ = std::fs::remove_dir_all(dir);
}

#[test]
fn big_frames_cross_as_guest_pages_and_on_the_stream_while_every_slot_is_lent() {
    let agent = test_dir("guest-ram-agent");
    let ram = guest_ram::GuestRam::serve(&agent.join("guest.sock")).unwrap();
    let compositor = Compositor::start_with("guest-ram", |cmd| {
        cmd.arg("--guest-socket").arg(agent.join("guest.sock"));
    });
    let mut app = App::connect_with_guest_ram(&compositor, ram);
    app.auto_ack = true;
    app.wait_json("ready");
    app.send_json(json!({"type": "output", "width": 800, "height": 600, "scale": 2.0, "refresh": 60000}));
    app.sync();
    // Big enough a frame for PAGES.
    let (w, h) = (400, 300);
    let mut client = Pattern::connect(&compositor, w, h);
    let content = pattern(w, h, 0);
    client.draw(&content, [0, 0, w, h], false);
    let window = app.wait_json("toplevel")["id"].as_u64().unwrap() as u32;
    let first = app.wait_commit("the first frame", |c| c.surface == window);
    assert_eq!(first.encoding, ENCODING_PAGES);
    assert_eq!(app.layers[&window].pixels, to_rgba(&content));

    let mut seed = 0u8;
    let mut frame = |client: &mut Pattern, app: &mut App| {
        seed += 1;
        // Changes every row in place: another pattern seed would scroll.
        let content: Vec<u8> = pattern(w, h, 0).iter().enumerate().map(|(i, b)| if i % 4 == 3 { *b } else { b ^ seed }).collect();
        client.draw(&content, [0, 0, w, h], false);
        let c = app.wait_commit("a frame", |c| c.surface == window && c.flags & FLAG_BUFFER != 0);
        assert_eq!(app.layers[&window].pixels, to_rgba(&content), "seq {}", c.seq);
        c
    };

    // Unreleased slots run out, and frames go on the stream until one comes back.
    app.release = false;
    let mut streamed = None;
    for _ in 0..100 {
        let c = frame(&mut client, &mut app);
        if c.encoding != ENCODING_PAGES {
            streamed = Some(c);
            break;
        }
    }
    assert!(streamed.is_some(), "every frame went as PAGES with no slot released");
    assert!(!app.lent.is_empty());
    app.release_lent();
    app.release = true;
    app.sync();
    assert_eq!(frame(&mut client, &mut app).encoding, ENCODING_PAGES);
    let _ = std::fs::remove_dir_all(&agent);
}

#[test]
fn a_stream_handed_over_on_the_gui_socket_becomes_the_connection_and_gets_its_hello() {
    let compositor = Compositor::start("handover");
    let (mut app, answer) = App::handed_over(&compositor);
    assert_eq!(answer["type"], "hello");
    assert_eq!(answer["version"], 1);
    app.wait_json("hello");
    app.wait_json("ready");
}

// An agent keeps running across a switch, so a newer compositor can face one
// that answers the Hello itself and sends a single zero byte.
#[test]
fn a_handover_from_an_agent_that_answered_the_hello_itself_still_works() {
    let compositor = Compositor::start("handover-old");
    // The first byte after it is the GUI hello's: an answer here would break the frame.
    let mut app = App::over(App::hand_over(&compositor, &[0]), None);
    app.wait_json("hello");
    app.wait_json("ready");
}

#[test]
fn a_handover_without_a_hello_ends_its_stream_and_nothing_else() {
    let compositor = Compositor::start("handover-bad");
    let mut alive = App::connect(&compositor);
    alive.wait_json("ready");
    for message in [&b"not json\n"[..], &br#"{"type":"error"}"#[..], &b"{\"type\":\"hello\",\"ver"[..]] {
        let mut stream = App::hand_over(&compositor, message);
        assert_eq!(stream.read(&mut [0u8]).unwrap(), 0, "after {:?}", String::from_utf8_lossy(message));
    }
    // The served app kept its connection: it still gets an answer.
    alive.send_json(json!({"type": "launch", "id": "l1", "app": "no.such.app", "action": "", "tab": ""}));
    alive.wait_json_where("launch-failed", |v| v["id"] == "l1");
}

#[test]
fn popups_stay_inside_their_window_and_data_control_is_offered() {
    let compositor = Compositor::start("popup");
    let mut app = App::connect(&compositor);
    app.auto_ack = true;
    app.wait_json("ready");
    app.send_json(json!({"type": "output", "width": 800, "height": 400, "scale": 2.0, "refresh": 60000}));
    app.sync();

    let (w, h) = (200, 100);
    let mut client = Pattern::connect(&compositor, w, h);
    for global in ["zwlr_data_control_manager_v1", "ext_data_control_manager_v1"] {
        assert!(client.globals.iter().any(|g| g == global), "{global} missing from {:?}", client.globals);
    }
    client.draw(&pattern(w, h, 0), [0, 0, w, h], false);
    let window = app.wait_json("toplevel")["id"].as_u64().unwrap() as u32;
    app.wait_commit("the toplevel's first commit", |c| c.surface == window);

    // Unconstrained it would hang 80 px past the right edge and 50 past the bottom.
    let geometry = client.popup([150, 60, 10, 10], (120, 80));
    assert_eq!(geometry, (80, 20, 120, 80));
    let surface = app.wait("the popup's surface", |m| match m {
        Msg::Json(v) if v["type"] == "surface" && v["role"] == "popup" => Some(v.clone()),
        _ => None,
    });
    assert_eq!((surface["window"].as_u64(), surface["parent"].as_u64()), (Some(window as u64), Some(window as u64)));
    let id = surface["id"].as_u64().unwrap() as u32;
    let commit = app.wait_commit("the popup's commit", |c| c.surface == id && c.flags & FLAG_BUFFER != 0);
    assert_eq!(commit.window, window);
    // Window pixels at scale 2, inside the 400x200 window.
    assert_eq!((commit.x, commit.y, commit.dst_width, commit.dst_height), (160, 40, 240, 160));
    assert_eq!(app.layers[&id].pixels, to_rgba(&pattern(120, 80, 7)));

    // A window drawn larger than it was configured shows only the configured part.
    app.send_json(json!({"type": "window", "id": window, "width": 240, "height": 120, "scale": 2.0,
        "focused": true, "visible": true, "maximized": true, "fullscreen": false}));
    client.dispatch_until("the smaller configure", |s| s.size == (120, 60));
    client.draw(&pattern(w, h, 1), [0, 0, w, h], false);
    client.roundtrip();
    assert_eq!(client.popup([150, 60, 10, 10], (120, 80)), (0, 0, 120, 60));
}

/// foot, a real client: set FOOT to its binary (with fonts reachable) to run.
#[test]
fn foot_renders_and_its_hashes_match() {
    let Ok(foot) = std::env::var("FOOT") else {
        eprintln!("FOOT is not set; skipping");
        return;
    };
    let compositor = Compositor::start("foot");
    let mut app = App::connect(&compositor);
    app.auto_ack = true;
    app.wait_json("ready");
    app.send_json(json!({"type": "output", "width": 1080, "height": 2400, "scale": 2.625, "refresh": 60000}));
    app.sync();

    let mut child = Command::new(foot)
        .args(["--override", "pad=0x0", "sh", "-c", "echo pocketnix; exec cat"])
        .env("XDG_RUNTIME_DIR", &compositor.dir)
        .env("WAYLAND_DISPLAY", "wl-test")
        .env_remove("DISPLAY")
        .stdout(Stdio::null())
        .spawn()
        .unwrap();
    let toplevel = app.wait_json("toplevel");
    assert_eq!(toplevel["appId"], "foot");
    let window = toplevel["id"].as_u64().unwrap() as u32;
    let first = app.wait_commit("foot's first frame", |c| c.window == window && c.flags & FLAG_BUFFER != 0);
    assert_eq!(compositor.logged_hash(first.surface, first.seq), format!("{}x{} {:016x}", first.width, first.height, first.hash));
    // Fractional scale: foot renders at 2.625 itself, so its buffer matches the window's pixels.
    assert_eq!((first.width, first.height), (first.dst_width, first.dst_height));

    app.send_json(json!({"type": "window", "id": window, "width": 1080, "height": 2400, "scale": 2.625,
        "focused": true, "visible": true, "maximized": true, "fullscreen": false}));
    let before = app.hashed;
    for key in [35u32, 18, 38, 38, 24] {
        app.send_binary(0x30, &[&window.to_be_bytes(), &key.to_be_bytes(), &[1]]);
        app.send_binary(0x30, &[&window.to_be_bytes(), &key.to_be_bytes(), &[0]]);
    }
    let patch = app.wait_commit("a patch from typing", |c| {
        c.window == window && c.flags & FLAG_BUFFER != 0 && c.flags & FLAG_FULL == 0
    });
    assert!(app.hashed > before);
    assert_eq!(compositor.logged_hash(patch.surface, patch.seq), format!("{}x{} {:016x}", patch.width, patch.height, patch.hash));
    let _ = child.kill();
    let _ = child.wait();
}

fn write(path: &Path, content: impl AsRef<[u8]>) {
    std::fs::create_dir_all(path.parent().unwrap()).unwrap();
    std::fs::write(path, content).unwrap();
}

fn png(width: u32, height: u32, rgba: [u8; 4]) -> Vec<u8> {
    let mut out = Vec::new();
    let mut encoder = png::Encoder::new(&mut out, width, height);
    encoder.set_color(png::ColorType::Rgba);
    encoder.set_depth(png::BitDepth::Eight);
    let data: Vec<u8> = (0..width * height).flat_map(|_| rgba).collect();
    encoder.write_header().unwrap().write_image_data(&data).unwrap();
    out
}

/// A PNG's size and RGBA pixels.
fn decode_png(bytes: &[u8]) -> (u32, u32, Vec<u8>) {
    let decoder = png::Decoder::new(std::io::Cursor::new(bytes));
    let mut reader = decoder.read_info().unwrap();
    let mut buf = vec![0; reader.output_buffer_size().unwrap()];
    let info = reader.next_frame(&mut buf).unwrap();
    assert_eq!(info.color_type, png::ColorType::Rgba);
    buf.truncate(info.buffer_size());
    (info.width, info.height, buf)
}

fn pixel(img: &(u32, u32, Vec<u8>), x: u32, y: u32) -> [u8; 4] {
    let at = ((y * img.0 + x) * 4) as usize;
    img.2[at..at + 4].try_into().unwrap()
}

fn square_svg(color: &str) -> String {
    format!(r#"<svg xmlns="http://www.w3.org/2000/svg" width="16" height="16"><rect width="16" height="16" fill="{color}"/></svg>"#)
}

fn entry(name: &str, extra: &str) -> String {
    format!("[Desktop Entry]\nType=Application\nName={name}\nExec=true\n{extra}\n")
}

fn ids(apps: &Value) -> Vec<String> {
    apps["apps"].as_array().unwrap().iter().map(|a| a["id"].as_str().unwrap().to_owned()).collect()
}

fn app_entry<'a>(apps: &'a Value, id: &str) -> &'a Value {
    apps["apps"].as_array().unwrap().iter().find(|a| a["id"] == id).unwrap()
}

#[test]
fn the_app_list_follows_the_data_dirs_and_renders_icons() {
    let dir = test_dir("apps-data");
    let (home, data1, data2) = (dir.join("home"), dir.join("data1"), dir.join("data2"));
    let apps1 = data1.join("applications");
    write(&home.join("applications/shadow.desktop"), entry("Mine", ""));
    write(&apps1.join("shadow.desktop"), entry("Theirs", ""));
    write(&apps1.join("hidden.desktop"), entry("Hidden", "Hidden=true"));
    write(&data2.join("applications/hidden.desktop"), entry("Shown later", ""));
    write(&apps1.join("sub/nested.desktop"), entry("Nested", ""));
    write(&apps1.join("term.desktop"), entry("Term", "Terminal=true"));
    write(&apps1.join("tryexec.desktop"), entry("Missing", "TryExec=pnc-no-such-program"));
    write(&apps1.join("tryexec-ok.desktop"), entry("Present", "TryExec=sh"));
    write(&apps1.join("noname.desktop"), "[Desktop Entry]\nType=Application\nExec=true\n");
    write(&apps1.join("noexec.desktop"), "[Desktop Entry]\nType=Application\nName=No exec\n");
    write(&apps1.join("dbus.desktop"), "[Desktop Entry]\nType=Application\nName=Bus\nDBusActivatable=true\n");
    write(&apps1.join("nodisplay.desktop"), entry("Quiet", "NoDisplay=true"));
    write(&apps1.join("onlyshow.desktop"), entry("Elsewhere", "OnlyShowIn=GNOME;"));
    write(&apps1.join("broken.desktop"), "[Desktop Entry]\nName=Broken\ngarbage\n");
    write(&apps1.join("link.desktop"), "[Desktop Entry]\nType=Link\nName=Link\nURL=https://example.org\n");
    write(&apps1.join("xpm.desktop"), entry("Old icon", "Icon=pnc-xpm"));
    write(&data1.join("pixmaps/pnc-xpm.xpm"), "/* XPM */");
    write(
        &apps1.join("calc.desktop"),
        "[Desktop Entry]\nType=Application\nName=Calculator\nName[da]=Lommeregner\nGenericName=Calc\n\
         Comment=Adds;\nKeywords=math;sum;\nKeywords[da]=matematik;\nCategories=Utility;Math;\nIcon=pnc-calc\n\
         Exec=calc\nActions=new;gone;\nStartupWMClass=CalcWM\n\n\
         [Desktop Action new]\nName=New window\nName[da_DK]=Nyt vindue\nIcon=pnc-pix\nExec=calc --new\n",
    );
    write(&apps1.join("same-icon.desktop"), entry("Same icon", "Icon=pnc-calc"));
    write(&data1.join("icons/hicolor/48x48/apps/pnc-calc.png"), png(48, 48, [0, 0, 255, 255]));
    write(&data1.join("icons/hicolor/scalable/apps/pnc-calc.svg"), square_svg("#ff0000"));
    write(&data1.join("pixmaps/pnc-pix.png"), png(32, 16, [0, 255, 0, 255]));
    // A profile: a symlink to one generation's tree.
    write(&dir.join("gen1/applications/gen.desktop"), entry("One", ""));
    std::os::unix::fs::symlink(dir.join("gen1"), dir.join("profile")).unwrap();

    let compositor = Compositor::start_with("apps", |cmd| {
        cmd.env("XDG_DATA_HOME", &home)
            .env("XDG_DATA_DIRS", format!("{}:{}:{}", data1.display(), data2.display(), dir.join("profile").display()))
            .env("HOME", &dir)
            .env("LANG", "da_DK.UTF-8")
            .env_remove("LC_ALL")
            .env_remove("LC_MESSAGES");
    });
    let mut app = App::connect(&compositor);
    let apps = app.wait_json("apps");
    app.wait_json("ready");
    // A hidden entry takes later directories' copies with it.
    assert_eq!(
        ids(&apps),
        ["calc", "dbus", "gen", "nodisplay", "onlyshow", "same-icon", "shadow", "sub-nested", "tryexec-ok", "xpm"],
        "{apps}"
    );
    let calc = app_entry(&apps, "calc");
    assert_eq!(calc["name"], "Lommeregner");
    assert_eq!(calc["genericName"], "Calc");
    assert_eq!(calc["comment"], "Adds;");
    assert_eq!(calc["keywords"], json!(["matematik"]));
    assert_eq!(calc["categories"], json!(["Utility", "Math"]));
    assert_eq!(calc["noDisplay"], false);
    let calc_key = calc["icon"].as_str().unwrap().to_owned();
    assert!(!calc_key.is_empty() && calc_key.bytes().all(|b| b.is_ascii_digit() || b.is_ascii_lowercase()));
    assert_eq!(app_entry(&apps, "same-icon")["icon"], calc_key.as_str());
    let actions = calc["actions"].as_array().unwrap();
    assert_eq!(actions.len(), 1, "{actions:?}");
    assert_eq!((&actions[0]["id"], &actions[0]["name"]), (&json!("new"), &json!("Nyt vindue")));
    let pix_key = actions[0]["icon"].as_str().unwrap().to_owned();
    assert!(!pix_key.is_empty() && pix_key != calc_key);
    assert_eq!(app_entry(&apps, "shadow")["name"], "Mine");
    assert_eq!(app_entry(&apps, "nodisplay")["noDisplay"], true);
    assert_eq!(app_entry(&apps, "onlyshow")["noDisplay"], true);
    assert_eq!(app_entry(&apps, "xpm")["icon"], "");

    // The SVG wins over the PNG and fills the square.
    let calc_icon = decode_png(&app.icon(&calc_key, 64));
    assert_eq!((calc_icon.0, calc_icon.1), (64, 64));
    assert_eq!(pixel(&calc_icon, 32, 32), [255, 0, 0, 255]);
    // A 2:1 pixmap is centred on transparency.
    let pix = decode_png(&app.icon(&pix_key, 32));
    assert_eq!((pix.0, pix.1), (32, 32));
    assert_eq!(pixel(&pix, 16, 2)[3], 0);
    assert_eq!(pixel(&pix, 16, 16), [0, 255, 0, 255]);
    assert!(app.icon("0123456789abcdef", 48).is_empty(), "an unknown key renders as no icon");

    // A new file in an applications directory shows up by itself.
    write(&home.join("applications/fresh.desktop"), entry("Fresh", ""));
    let apps = app.wait_json_where("apps", |v| ids(v).contains(&"fresh".to_owned()));
    assert_eq!(app_entry(&apps, "calc")["icon"], calc_key.as_str());

    // A switch replaces the profile's symlink, as nix-env and switch-to-configuration do.
    write(&dir.join("gen2/applications/gen.desktop"), entry("Two", ""));
    std::os::unix::fs::symlink(dir.join("gen2"), dir.join("profile.new")).unwrap();
    std::fs::rename(dir.join("profile.new"), dir.join("profile")).unwrap();
    app.wait_json_where("apps", |v| v["apps"].as_array().unwrap().iter().any(|a| a["id"] == "gen" && a["name"] == "Two"));

    // Icon directories aren't watched: SIGHUP rescans, and new content gets a new key.
    write(&data1.join("icons/hicolor/scalable/apps/pnc-calc.svg"), square_svg("#0000ff"));
    // SAFETY: signalling the child we started.
    unsafe { libc::kill(compositor.child.id() as i32, libc::SIGHUP) };
    let apps = app.wait_json_where("apps", |v| app_entry(v, "calc")["icon"] != calc_key.as_str());
    let new_key = app_entry(&apps, "calc")["icon"].as_str().unwrap().to_owned();
    assert_eq!(pixel(&decode_png(&app.icon(&new_key, 64)), 32, 32), [0, 0, 255, 255]);
    let _ = std::fs::remove_dir_all(&dir);
}

/// Stand-ins for systemd-cat and systemd-run that log their arguments and
/// run the command; the build sandbox has no user manager.
fn fake_systemd(dir: &Path) -> (PathBuf, PathBuf) {
    let bin = dir.join("bin");
    let log = dir.join("run.log");
    write(&bin.join("systemd-cat"), "#!/bin/sh\nwhile case \"$1\" in -*) true;; *) false;; esac; do shift; done\nexec \"$@\"\n");
    write(
        &bin.join("systemd-run"),
        format!("#!/bin/sh\necho \"$@\" >> '{}'\nwhile [ \"$1\" != -- ]; do shift; done\nshift\nexec \"$@\"\n", log.display()),
    );
    for f in ["systemd-cat", "systemd-run"] {
        std::fs::set_permissions(bin.join(f), std::fs::Permissions::from_mode(0o755)).unwrap();
    }
    (bin, log)
}

/// The Exec line that runs `wayland_child` with this app id.
fn child_exec(app_id: &str, extra_env: &str) -> String {
    let exe = std::env::current_exe().unwrap();
    format!("env PNC_CHILD={app_id} {extra_env} {} wayland_child --exact", exe.display())
}

fn start_launcher(name: &str, apps: &[(&str, String)]) -> (Compositor, PathBuf, PathBuf) {
    let dir = test_dir(&format!("{name}-data"));
    for (id, content) in apps {
        write(&dir.join(format!("data/applications/{id}.desktop")), content);
    }
    let (bin, log) = fake_systemd(&dir);
    let data = dir.join("data");
    let path = format!("{}:{}", bin.display(), std::env::var("PATH").unwrap_or_default());
    let compositor = Compositor::start_with(name, |cmd| {
        cmd.env("XDG_DATA_HOME", dir.join("home"))
            .env("XDG_DATA_DIRS", &data)
            .env("HOME", &dir)
            .env("PATH", path);
    });
    (compositor, dir, log)
}

fn connect_ready(compositor: &Compositor) -> App {
    let mut app = App::connect(compositor);
    app.auto_ack = true;
    app.wait_json("ready");
    app.send_json(json!({"type": "output", "width": 800, "height": 600, "scale": 1.0, "refresh": 60000}));
    app
}

#[test]
fn launches_bind_their_window_and_end_once() {
    let (compositor, dir, log) = start_launcher(
        "launch",
        &[
            // Its app id isn't the entry's: only the token can bind it.
            ("test.child", format!("[Desktop Entry]\nType=Application\nName=Child\nExec={}\n", child_exec("other.id", ""))),
            (
                "test.notoken",
                format!("[Desktop Entry]\nType=Application\nName=No token\nExec={}\n", child_exec("test.notoken", "PNC_CHILD_NO_TOKEN=1")),
            ),
            ("test.false", "[Desktop Entry]\nType=Application\nName=Fails\nExec=false\n".into()),
        ],
    );
    let mut app = connect_ready(&compositor);

    let launch = |app: &mut App, id: &str, entry: &str, action: &str, tab: &str| {
        app.send_json(json!({"type": "launch", "id": id, "app": entry, "action": action, "tab": tab}));
    };
    launch(&mut app, "l1", "test.child", "", "0123456789abcdef");
    app.wait_json_where("launch-started", |v| v["id"] == "l1");
    let t1 = app.wait_json_where("toplevel", |v| v["launch"] == "l1");
    assert_eq!(t1["appId"], "other.id");
    assert_eq!(t1["app"], "test.child");
    assert_eq!(t1["tab"], "0123456789abcdef");
    assert_eq!(t1["window"], t1["id"]);
    assert_eq!(t1["title"], "tab=0123456789abcdef token=true");
    let run = std::fs::read_to_string(&log).unwrap();
    assert!(run.contains("--user --scope --slice=app.slice"), "{run}");
    assert!(run.contains("--unit=app-pocketnix-test.child-"), "{run}");

    // A launch sent again gets its state again.
    launch(&mut app, "l1", "test.child", "", "");
    let again = app.wait_json("activate");
    assert_eq!((&again["window"], &again["launch"]), (&t1["id"], &json!("l1")));

    launch(&mut app, "l2", "test.notoken", "", "");
    let t2 = app.wait_json_where("toplevel", |v| v["appId"] == "test.notoken");
    assert_eq!((&t2["launch"], &t2["app"], &t2["tab"]), (&json!("l2"), &json!("test.notoken"), &json!("")));
    assert_eq!(t2["title"], "tab= token=true");

    launch(&mut app, "l3", "test.false", "", "");
    let failed = app.wait_json_where("launch-failed", |v| v["id"] == "l3");
    assert_eq!(failed["reason"], "exec");
    let message = failed["message"].as_str().unwrap();
    assert!(message.split(|c: char| !c.is_ascii_digit()).any(|n| n == "1"), "{message:?} doesn't name status 1");
    launch(&mut app, "l4", "nope", "", "");
    assert_eq!(app.wait_json_where("launch-failed", |v| v["id"] == "l4")["reason"], "unknown");
    launch(&mut app, "l4", "nope", "", "");
    assert_eq!(app.wait_json_where("launch-failed", |v| v["id"] == "l4")["reason"], "unknown");
    launch(&mut app, "l5", "test.child", "nope", "");
    assert_eq!(app.wait_json_where("launch-failed", |v| v["id"] == "l5")["reason"], "unknown");

    // Its window closed: the launch says so when sent again.
    app.send_json(json!({"type": "close", "id": t1["id"]}));
    app.wait_json_where("toplevel-removed", |v| v["id"] == t1["id"]);
    launch(&mut app, "l1", "test.child", "", "");
    assert_eq!(app.wait_json_where("launch-failed", |v| v["id"] == "l1")["reason"], "closed");

    launch(&mut app, "not an id", "test.child", "", "");
    app.wait_json("error");
    let deadline = Instant::now() + TIMEOUT;
    while app.read_frame().is_some() {
        assert!(Instant::now() < deadline, "the connection stayed open");
    }
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn a_client_from_a_tab_lands_in_it_and_moves() {
    let (compositor, dir, _) = start_launcher("tab", &[]);
    let mut app = connect_ready(&compositor);
    let spawn = |app_id: &str, tab: &str| {
        Command::new(std::env::current_exe().unwrap())
            .args(["wayland_child", "--exact"])
            .env("PNC_CHILD", app_id)
            .env("POCKETNIX_TAB", tab)
            .env("WAYLAND_DISPLAY", "wl-test")
            .env("XDG_RUNTIME_DIR", &compositor.dir)
            .env_remove("XDG_ACTIVATION_TOKEN")
            .stdout(Stdio::null())
            .spawn()
            .unwrap()
    };
    let mut good = spawn("tab.good", "fedcba9876543210");
    let t = app.wait_json_where("toplevel", |v| v["appId"] == "tab.good");
    assert_eq!((&t["tab"], &t["launch"]), (&json!("fedcba9876543210"), &json!("")));
    let mut bad = spawn("tab.bad", "not a tab!");
    assert_eq!(app.wait_json_where("toplevel", |v| v["appId"] == "tab.bad")["tab"], "");

    app.send_json(json!({"type": "move", "id": t["id"], "tab": "0011223344556677"}));
    let moved = app.wait_json_where("toplevel", |v| v["id"] == t["id"]);
    assert_eq!(moved["tab"], "0011223344556677");
    app.send_json(json!({"type": "move", "id": t["id"], "tab": ""}));
    assert_eq!(app.wait_json_where("toplevel", |v| v["id"] == t["id"])["tab"], "");
    for child in [&mut good, &mut bad] {
        let _ = child.kill();
        let _ = child.wait();
    }
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn a_dialog_draws_inside_its_parents_window() {
    let compositor = Compositor::start("dialog");
    let mut app = connect_ready(&compositor);
    app.sync();
    let (w, h) = (200, 100);
    let mut client = Pattern::connect(&compositor, w, h);
    client.draw(&pattern(w, h, 0), [0, 0, w, h], false);
    let window = app.wait_json("toplevel")["id"].as_u64().unwrap() as u32;
    app.send_json(json!({"type": "window", "id": window, "width": 400, "height": 300, "scale": 1.0,
        "focused": true, "visible": true, "maximized": false, "fullscreen": false}));
    client.dispatch_until("keyboard focus", |s| s.keyboard_focus);

    let parent = client.toplevel.clone();
    let dialog = client.dialog(&parent, 60, 40, 3);
    // Bounded by what the window shows: drawn 200x100 of its configured 400x300.
    assert_eq!(client.state.dialog_bounds, Some((200, 100)));
    let d = app.wait_json_where("toplevel", |v| v["parent"] == window);
    let id = d["id"].as_u64().unwrap() as u32;
    assert_eq!((&d["window"], &d["tab"], &d["appId"]), (&json!(window), &json!(""), &json!("test.pattern")));
    let surface = app.wait_json_where("surface", |v| v["toplevel"] == id);
    assert_eq!((&surface["window"], &surface["role"], &surface["parent"]), (&json!(window), &json!("toplevel"), &json!(0)));
    let commit = app.wait_commit("the dialog's commit", |c| c.surface == id && c.flags & FLAG_BUFFER != 0);
    assert_eq!(commit.window, window);
    assert_eq!((commit.x, commit.y, commit.dst_width, commit.dst_height), (70, 30, 60, 40), "centred on its parent");
    let dialog_surface = dialog.surface.clone();
    client.dispatch_until("the dialog's keyboard focus", |s| s.keyboard_surface.as_ref() == Some(&dialog_surface));

    // Its popups may use the whole window: anchored at its corner, this one slides into the window's.
    assert_eq!(client.popup_from(&dialog.xdg_surface, [50, 30, 10, 10], (120, 80)), (10, -10, 120, 80));

    let press = |app: &mut App, x: f32, y: f32| {
        for state in [1u8, 0] {
            app.send_binary(
                0x21,
                &[&window.to_be_bytes(), &x.to_be_bytes(), &y.to_be_bytes(), &BTN_LEFT.to_be_bytes(), &[state]],
            );
        }
    };
    let main = client.surface.clone();
    press(&mut app, 10.0, 10.0);
    client.dispatch_until("the parent's keyboard focus", |s| s.keyboard_surface.as_ref() == Some(&main));
    // Left of the popup, which covers the dialog's right part.
    press(&mut app, 75.0, 60.0);
    client.dispatch_until("the dialog's keyboard focus again", |s| {
        s.keyboard_surface.as_ref() == Some(&dialog_surface) && s.pointer_surface.as_ref() == Some(&dialog_surface)
    });

    // Modal: the parent takes no presses and no focus.
    let wm_dialog: XdgWmDialogV1 = client.registry.bind(&client.qh, 1..=1, ()).unwrap();
    wm_dialog.get_xdg_dialog(&dialog.toplevel, &client.qh, ()).set_modal();
    client.roundtrip();
    let buttons = |s: &Wl| s.pointer.iter().filter(|e| e.starts_with("button")).count();
    let before = buttons(&client.state);
    press(&mut app, 10.0, 10.0);
    app.send_binary(0x20, &[&window.to_be_bytes(), &11f32.to_be_bytes(), &11f32.to_be_bytes()]);
    client.dispatch_until("the pointer over the parent", |s| s.pointer_surface.as_ref() == Some(&main));
    client.roundtrip();
    assert_eq!(buttons(&client.state), before, "a press reached a modal dialog's parent");
    assert_eq!(client.state.keyboard_surface.as_ref(), Some(&dialog_surface));

    // Gone: the app forgets it, and focus returns to the parent.
    dialog.toplevel.destroy();
    dialog.xdg_surface.destroy();
    dialog.surface.destroy();
    client.roundtrip();
    app.wait_json_where("toplevel-removed", |v| v["id"] == id);
    client.dispatch_until("the parent's keyboard focus back", |s| s.keyboard_surface.as_ref() == Some(&main));
}

/// A 400 × 300 window for dialogs to fit in, whose height `resize` changes.
struct DialogHost {
    app: App,
    client: Pattern,
    window: u32,
    _compositor: Compositor,
}

impl DialogHost {
    fn start(name: &str) -> Self {
        let compositor = Compositor::start(name);
        let mut app = connect_ready(&compositor);
        app.sync();
        let mut client = Pattern::connect(&compositor, 400, 300);
        client.draw(&pattern(400, 300, 0), [0, 0, 400, 300], false);
        let window = app.wait_json("toplevel")["id"].as_u64().unwrap() as u32;
        let mut host = DialogHost { app, client, window, _compositor: compositor };
        host.resize(300);
        host
    }

    /// Gives the window `height`, as a keyboard opening or closing does. The client keeps drawing 400 × 300.
    fn resize(&mut self, height: i32) {
        self.app.send_json(json!({"type": "window", "id": self.window, "width": 400, "height": height, "scale": 1.0,
            "focused": true, "visible": true, "maximized": false, "fullscreen": false}));
        self.client.dispatch_until("the window's configure", |s| s.size == (400, height));
        self.client.draw(&pattern(400, 300, 0), [0, 0, 400, 300], false);
        self.settle();
    }

    /// Returns once the client has what the compositor sends for all it did.
    fn settle(&mut self) {
        for _ in 0..3 {
            self.client.roundtrip();
            self.app.sync();
        }
        self.client.roundtrip();
    }

    fn dialog(&mut self, w: i32, h: i32) -> Dialog {
        let parent = self.client.toplevel.clone();
        let dialog = self.client.dialog(&parent, w, h, 3);
        self.settle();
        dialog
    }

    /// Draws `dialog` `w` × `h`, in answer to its last configure.
    fn draw(&mut self, dialog: &Dialog, w: i32, h: i32) {
        self.client.draw_dialog(dialog, w, h, 3);
        self.settle();
    }

    /// The sizes the dialogs' configures had since the last call.
    fn sizes(&mut self) -> Vec<(i32, i32)> {
        std::mem::take(&mut self.client.state.dialog_sizes)
    }
}

#[test]
fn a_fitted_dialog_grows_back_with_its_window() {
    let mut host = DialogHost::start("dialog-grows-back");
    let dialog = host.dialog(200, 200);
    host.resize(250);
    let sizes = host.sizes();
    assert!(sizes.iter().all(|s| *s == (0, 0)), "a dialog that fits was sent a size: {sizes:?}");

    host.resize(150);
    assert_eq!(host.sizes(), [(200, 150)]);
    host.draw(&dialog, 192, 144);
    assert_eq!(host.sizes(), [], "a size rounded down was answered");
    host.resize(100);
    assert_eq!(host.sizes(), [(200, 100)]);
    host.draw(&dialog, 200, 120);
    assert_eq!(host.sizes(), [], "a minimum size the window can't hold was answered");

    host.resize(180);
    assert_eq!(host.sizes(), [(200, 180)]);
    host.draw(&dialog, 200, 180);
    host.resize(300);
    assert_eq!(host.sizes(), [(200, 200)], "it fits again, at the size it wanted");
    host.draw(&dialog, 200, 200);
    host.resize(250);
    assert_eq!(host.sizes(), []);

    // It grows by itself.
    host.draw(&dialog, 200, 280);
    assert_eq!(host.sizes(), [(200, 250)]);
    host.draw(&dialog, 200, 250);
    host.resize(300);
    assert_eq!(host.sizes(), [(200, 280)]);
}

#[test]
fn a_dialog_given_another_parent_keeps_its_fitted_size() {
    let mut host = DialogHost::start("dialog-reparented");
    let other = host.dialog(50, 50);
    let dialog = host.dialog(200, 200);
    host.resize(100);
    host.draw(&dialog, 200, 100);
    dialog.toplevel.set_parent(Some(&other.toplevel));
    host.settle();
    host.sizes();
    host.resize(300);
    assert_eq!(host.sizes(), []);
}

fn f(v: f32) -> [u8; 4] {
    v.to_be_bytes()
}

#[test]
fn full_screen_asked_before_mapping_follows_the_toplevel() {
    let compositor = Compositor::start("early-fullscreen");
    let mut app = App::connect(&compositor);
    app.wait_json("ready");
    app.send_json(json!({"type": "output", "width": 800, "height": 600, "scale": 1.0, "refresh": 60000}));
    app.sync();

    let (w, h) = (200, 100);
    let mut client = Pattern::connect(&compositor, w, h);
    client.toplevel.set_fullscreen(None);
    client.roundtrip();
    client.draw(&pattern(w, h, 0), [0, 0, w, h], false);
    let toplevel = app.wait_json("toplevel");
    let request = app.wait_json("toplevel-request");
    assert_eq!((&request["id"], &request["request"]), (&toplevel["id"], &json!("fullscreen")));
}

#[test]
fn full_screen_asked_before_the_first_commit_keeps_the_first_configure() {
    let entry = "[Desktop Entry]\nType=Application\nName=Pattern\nExec=true\n";
    let (compositor, dir, _) = start_launcher("fullscreen-first", &[("test.pattern", entry.into())]);
    let mut app = connect_ready(&compositor);
    app.send_json(json!({"type": "output", "width": 800, "height": 600, "scale": 2.0, "refresh": 60000}));
    app.send_json(json!({"type": "settings", "size": 0.75, "apps": {"test.pattern": {"size": 0.5}}}));
    app.sync();
    let (w, h) = (200, 100);
    let mut client = Pattern::connect_after(&compositor, w, h, wl_shm::Format::Argb8888, |t| t.set_fullscreen(None));
    assert_eq!(client.state.size, (800, 600), "the output's size at 2 × 0.5");
    assert_eq!(client.state.bounds, Some((800, 600)));
    client.draw(&pattern(w, h, 0), [0, 0, w, h], false);
    let toplevel = app.wait_json("toplevel");
    let request = app.wait_json("toplevel-request");
    assert_eq!((&request["id"], &request["request"]), (&toplevel["id"], &json!("fullscreen")));
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn touch_lands_on_the_surface_under_each_point() {
    let compositor = Compositor::start("touch");
    let mut app = App::connect(&compositor);
    app.auto_ack = true;
    app.wait_json("ready");
    app.send_json(json!({"type": "output", "width": 800, "height": 600, "scale": 1.75, "refresh": 60000}));
    app.sync();

    let (w, h) = (200, 100);
    let mut client = Pattern::connect(&compositor, w, h);
    client.dispatch_until("a wl_touch", |s| s.has_touch);
    client.draw(&pattern(w, h, 0), [0, 0, w, h], false);
    let t = app.wait_json("toplevel");
    assert_eq!((&t["touch"], &t["scale"]), (&json!(true), &json!(1.75)));
    let window = t["id"].as_u64().unwrap() as u32;
    app.send_json(json!({"type": "window", "id": window, "width": 700, "height": 350, "scale": 1.75,
        "focused": true, "visible": true, "maximized": false, "fullscreen": false}));
    client.dispatch_until("the window's configure", |s| s.size == (400, 200));

    // At 1.75 a popup's edges round on their own: logical (160, 70) to (200, 100).
    assert_eq!(client.popup([150, 60, 10, 10], (40, 30)), (160, 70, 40, 30));
    let popup = app.wait_json_where("surface", |v| v["role"] == "popup")["id"].as_u64().unwrap() as u32;
    let commit = app.wait_commit("the popup's commit", |c| c.surface == popup && c.flags & FLAG_BUFFER != 0);
    assert_eq!((commit.x, commit.y, commit.dst_width, commit.dst_height), (280, 123, 70, 52));

    let w32 = window.to_be_bytes();
    // One finger on the toplevel, then one on the popup, in window pixels.
    app.send_binary(0x40, &[&w32, &7u32.to_be_bytes(), &f(35.0), &f(52.5)]);
    app.send_binary(0x44, &[&w32]);
    app.send_binary(0x40, &[&w32, &9u32.to_be_bytes(), &f(297.5), &f(140.0)]);
    app.send_binary(0x44, &[&w32]);
    // The first moves past its surface's edge and stays its surface's.
    app.send_binary(0x42, &[&w32, &7u32.to_be_bytes(), &f(420.0), &f(280.0)]);
    app.send_binary(0x44, &[&w32]);
    app.send_binary(0x41, &[&w32, &7u32.to_be_bytes()]);
    app.send_binary(0x41, &[&w32, &9u32.to_be_bytes()]);
    app.send_binary(0x44, &[&w32]);
    client.dispatch_until("both points up", |s| s.touch.iter().filter(|e| *e == "frame").count() == 4);
    assert_eq!(
        client.state.touch,
        ["down 0 20 30", "frame", "down 1 10 10", "frame", "motion 0 240 160", "frame", "up 0", "up 1", "frame"]
    );
    let popup_surface = client.popup_surface.clone().unwrap();
    assert_eq!(client.state.touch_surfaces, [client.surface.clone(), popup_surface]);

    // A cancel ends a point without effect.
    client.state.touch.clear();
    app.send_binary(0x40, &[&w32, &7u32.to_be_bytes(), &f(35.0), &f(52.5)]);
    app.send_binary(0x44, &[&w32]);
    app.send_binary(0x43, &[&w32]);
    app.send_binary(0x41, &[&w32, &7u32.to_be_bytes()]);
    app.send_binary(0x44, &[&w32]);
    client.dispatch_until("the cancel", |s| s.touch.iter().any(|e| e == "cancel"));
    client.roundtrip();
    assert_eq!(client.state.touch[..2], ["down 0 20 30", "frame"]);
    assert_eq!(client.state.touch.last().map(String::as_str), Some("cancel"));
    assert!(!client.state.touch.iter().any(|e| e.starts_with("up")), "{:?}", client.state.touch);

    // A new scale dismisses the popups, placed for the old logical size.
    app.send_json(json!({"type": "window", "id": window, "width": 700, "height": 350, "scale": 2.0,
        "focused": true, "visible": true, "maximized": false, "fullscreen": false}));
    client.dispatch_until("the popup's dismissal", |s| s.popup_done);

    // A point the app never lifts ends with its connection.
    client.state.touch.clear();
    app.send_binary(0x40, &[&w32, &3u32.to_be_bytes(), &f(40.0), &f(60.0)]);
    app.send_binary(0x44, &[&w32]);
    client.dispatch_until("the point", |s| s.touch.iter().any(|e| e == "frame"));
    drop(app);
    client.dispatch_until("the cancel", |s| s.touch.iter().any(|e| e == "cancel"));
}

/// One finger drags, the other goes on touching what it's on.
#[test]
fn a_drag_and_drop_follows_a_finger() {
    let (_compositor, mut app, mut client, window) = start_typing("touch-drag");
    let manager: WlDataDeviceManager = client.registry.bind(&client.qh, 3..=3, ()).unwrap();
    let device = manager.get_data_device(&client.seat, &client.qh, ());
    let (dragging, other) = (1, 2);
    let settle = |app: &mut App, client: &mut Pattern| {
        app.sync();
        client.roundtrip();
    };

    for (cancel, end) in [(false, ["drop", "drop performed", "leave"].as_slice()), (true, &["leave", "cancelled"])] {
        client.state.touch.clear();
        client.state.dnd.clear();
        app.touch_down(window, other, 100.0, 50.0);
        app.touch_down(window, dragging, 10.0, 10.0);
        settle(&mut app, &mut client);
        let source = manager.create_data_source(&client.qh, ());
        source.offer("text/plain".into());
        source.set_actions(DndAction::Copy);
        device.start_drag(Some(&source), &client.surface, None, *client.state.touch_serials.last().unwrap());
        settle(&mut app, &mut client);
        for x in [20.0, 30.0] {
            app.touch_motion(window, dragging, x, 10.0);
            settle(&mut app, &mut client);
        }
        assert_eq!(client.state.dnd, ["enter", "motion"], "cancel: {cancel}");
        app.touch_motion(window, other, 110.0, 50.0);
        settle(&mut app, &mut client);
        assert_eq!(client.state.touch.last_chunk(), Some(&["motion 0 110 50".to_owned(), "frame".to_owned()]));

        client.state.dnd.clear();
        client.state.touch.clear();
        if cancel {
            app.send_binary(0x43, &[&window.to_be_bytes()]);
        } else {
            app.touch_up(window, dragging);
            app.touch_up(window, other);
        }
        settle(&mut app, &mut client);
        assert_eq!(client.state.dnd, end, "cancel: {cancel}");
        // The dragging finger's own end isn't the client's to see: the drag took it over.
        let touch: &[&str] = if cancel { &["cancel"] } else { &["up 0", "frame"] };
        assert_eq!(client.state.touch, touch, "cancel: {cancel}");
    }

    // The next touch is an ordinary one again.
    client.state.touch.clear();
    app.touch_down(window, dragging, 10.0, 10.0);
    app.touch_up(window, dragging);
    settle(&mut app, &mut client);
    assert_eq!(client.state.touch, ["down 0 10 10", "frame", "up 0", "frame"]);
}

/// What a window shows at a point is what the pointer is on there.
#[test]
fn subsurfaces_stack_as_their_client_placed_them() {
    let (_compositor, mut app, mut client, window) = start_typing("subsurfaces");
    let root = client.surface.clone();
    let (above, _above) = client.subsurface(&root, (20, 20), 50, 50);
    let (nested, _nested) = client.subsurface(&above, (10, 10), 20, 20);
    let (under_above, sub) = client.subsurface(&above, (-10, -10), 30, 30);
    sub.place_below(&above);
    let (_, sub) = client.subsurface(&root, (100, -20), 40, 40);
    sub.place_below(&root);
    let (sibling, sibling_sub) = client.subsurface(&root, (60, 20), 45, 45);
    above.commit();
    root.commit();

    let check = |app: &mut App, client: &mut Pattern, points: &[(i32, i32, &WlSurface, (u32, u32))]| {
        client.roundtrip();
        app.sync();
        for (x, y, surface, size) in points {
            assert_eq!(app.shown_at(window, *x, *y), Some(*size), "shown at {x},{y}");
            app.motion(window, *x as f32, *y as f32);
            app.sync();
            client.roundtrip();
            assert_eq!(client.state.pointer_surface.as_ref(), Some(*surface), "the pointer at {x},{y}");
        }
    };
    check(&mut app, &mut client, &[
        (35, 35, &nested, (20, 20)),
        (25, 25, &above, (50, 50)),
        (15, 15, &under_above, (30, 30)),
        (110, 10, &root, (200, 100)),
        (65, 30, &sibling, (45, 45)),
    ]);
    assert!(app.placed.values().any(|c| c.z == 0 && c.dst_width == 40), "what's below the root is the bottom");

    sibling_sub.place_below(&above);
    root.commit();
    check(&mut app, &mut client, &[(65, 30, &above, (50, 50)), (90, 30, &sibling, (45, 45))]);
}

/// The app sends POINTER_LEAVE a moment late, when the pointer may be pressed in the next window.
#[test]
fn a_late_pointer_leave_leaves_the_next_windows_press_alone() {
    let (compositor, mut app, mut first, a) = start_typing("late-leave");
    let (mut second, b) = focused_client(&compositor, &mut app);
    app.motion(a, 10.0, 10.0);
    app.motion(b, 10.0, 10.0);
    app.left_button(b, 10.0, 10.0, true);
    app.pointer_leave(a);
    app.sync();
    first.roundtrip();
    second.roundtrip();
    assert!(first.state.pointer.contains(&"leave".to_owned()), "the first window kept the pointer: {:?}", first.state.pointer);
    let pressed = format!("button {BTN_LEFT} 1");
    let (_, after) = second.state.pointer.split_at(second.state.pointer.iter().position(|e| *e == pressed).unwrap() + 1);
    assert!(after.iter().all(|e| e == "frame"), "after the press: {after:?}");

    // Its own leave still ends it.
    app.pointer_leave(b);
    app.sync();
    second.roundtrip();
    assert!(second.state.pointer.contains(&"leave".to_owned()), "{:?}", second.state.pointer);
}

/// 1080 pixels at 2.625 are 411.4 logical, so a window of 411 ends inside its last pixel.
#[test]
fn a_windows_last_pixels_are_inside_it() {
    let compositor = Compositor::start("last-pixels");
    let mut app = connect_ready(&compositor);
    let (px, scale, logical) = (1080, 2.625, 411);
    app.send_json(json!({"type": "output", "width": px, "height": px, "scale": scale, "refresh": 60000}));
    app.sync();
    let mut client = Pattern::connect(&compositor, logical, logical);
    client.draw(&pattern(logical, logical, 0), [0, 0, logical, logical], false);
    let window = app.wait_json("toplevel")["id"].as_u64().unwrap() as u32;
    app.send_json(json!({"type": "window", "id": window, "width": px, "height": px, "scale": scale, "focused": true, "visible": true}));
    let (middle, last) = (px as f32 / 2.0, px as f32 - 1.0);
    for (x, y) in [(last, middle), (middle, last), (last, last)] {
        client.state.pointer.clear();
        client.state.touch.clear();
        app.left_button(window, x, y, true);
        app.left_button(window, x, y, false);
        app.touch_down(window, 0, x, y);
        app.touch_up(window, 0);
        app.sync();
        client.roundtrip();
        assert!(client.state.pointer.contains(&format!("button {BTN_LEFT} 1")), "a click at {x},{y}: {:?}", client.state.pointer);
        assert!(client.state.touch.contains(&"up 0".to_owned()), "a touch at {x},{y}: {:?}", client.state.touch);
    }

    // A drag that leaves the window goes on past its edge.
    client.state.touch.clear();
    app.touch_down(window, 0, middle, middle);
    app.touch_motion(window, 0, px as f32 + 105.0, middle);
    app.sync();
    client.roundtrip();
    let x: f64 = client.state.touch.iter().find_map(|e| e.strip_prefix("motion 0 ")?.split(' ').next()?.parse().ok()).unwrap();
    assert!((x - 451.4).abs() < 0.1, "the drag is at {x}");
}

#[test]
fn a_new_window_opens_at_its_apps_size_factor() {
    let entry = "[Desktop Entry]\nType=Application\nName=Pattern\nExec=true\n";
    let (compositor, dir, _) = start_launcher("settings", &[("test.pattern", entry.into())]);
    let mut app = connect_ready(&compositor);
    app.send_json(json!({"type": "output", "width": 800, "height": 600, "scale": 2.0, "refresh": 60000}));
    app.send_json(json!({"type": "settings", "size": 0.75, "apps": {"test.pattern": {"size": 0.5}}}));
    app.sync();
    let (w, h) = (200, 100);
    let mut client = Pattern::connect(&compositor, w, h);
    assert_eq!(client.state.size, (800, 600), "the output's size at 2 × 0.5");
    client.draw(&pattern(w, h, 0), [0, 0, w, h], false);
    let t = app.wait_json("toplevel");
    assert_eq!((&t["scale"], &t["width"]), (&json!(1.0), &json!(200)));
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn text_input_bridges_the_ime() {
    let compositor = Compositor::start("text-input");
    let mut app = connect_ready(&compositor);
    app.send_json(json!({"type": "output", "width": 800, "height": 600, "scale": 2.0, "refresh": 60000}));
    app.sync();
    let (w, h) = (200, 100);
    let mut client = Pattern::connect(&compositor, w, h);
    let ti = client.text_input();
    client.draw(&pattern(w, h, 0), [0, 0, w, h], false);
    let window = app.wait_json("toplevel")["id"].as_u64().unwrap() as u32;
    app.send_json(json!({"type": "window", "id": window, "width": 400, "height": 200, "scale": 2.0,
        "focused": true, "visible": true, "maximized": false, "fullscreen": false}));
    let main = client.surface.clone();
    client.dispatch_until("the text input's enter", |s| s.ti_entered.as_ref() == Some(&main));

    // Offsets are UTF-8 bytes: the cursor is after "wö", byte 10 of 13.
    ti.enable();
    ti.set_surrounding_text("héllo wörld".into(), 10, 10);
    ti.set_content_type(
        zwp_text_input_v3::ContentHint::Spellcheck | zwp_text_input_v3::ContentHint::Multiline,
        zwp_text_input_v3::ContentPurpose::Email,
    );
    ti.set_cursor_rectangle(10, 5, 2, 12);
    ti.commit();
    client.roundtrip();
    let state = app.wait_json_where("text-input", |v| v["session"] != 0);
    assert_eq!(
        state,
        json!({"type": "text-input", "window": window, "session": 1, "applied": 0, "text": "héllo wörld",
            "cursor": 10, "anchor": 10, "cause": "other", "purpose": "email", "hints": ["spellcheck", "multiline"],
            "cursorRect": {"x": 20, "y": 10, "width": 4, "height": 24}})
    );

    // Replace "ö" (2 bytes) with "ø", and show a preedit after it.
    app.send_json(json!({"type": "ime", "session": 1, "serial": 1, "deleteBefore": 2, "commit": "ø", "preedit": "ab"}));
    client.dispatch_until("the IME's done", |s| s.ti.iter().any(|e| e.starts_with("done")));
    assert_eq!(client.state.ti, ["delete 2 0", "commit ø", "preedit ab 2 2", "done 1"]);
    ti.set_surrounding_text("héllo wørld".into(), 10, 10);
    ti.set_text_change_cause(zwp_text_input_v3::ChangeCause::InputMethod);
    ti.commit();
    client.roundtrip();
    let applied = app.wait_json_where("text-input", |v| v["applied"] == 1);
    assert_eq!(
        (&applied["session"], &applied["text"], &applied["cause"]),
        (&json!(1), &json!("héllo wørld"), &json!("input-method"))
    );

    // A new connection replays it, its sessions counting from 1 again.
    let mut app = App::connect(&compositor);
    app.auto_ack = true;
    let replayed = app.wait_json("text-input");
    assert_eq!(
        (&replayed["session"], &replayed["applied"], &replayed["text"]),
        (&json!(1), &json!(0), &json!("héllo wørld"))
    );
    app.wait_json("ready");

    // Enabling again is a new session, and an edit for the old one is dropped.
    ti.enable();
    ti.commit();
    client.roundtrip();
    let fresh = app.wait_json_where("text-input", |v| v["session"] == 2);
    assert_eq!(fresh["text"], Value::Null);
    client.state.ti.clear();
    app.send_json(json!({"type": "ime", "session": 1, "serial": 1, "commit": "stale"}));
    app.send_json(json!({"type": "ime", "session": 2, "serial": 2, "commit": "fresh"}));
    client.dispatch_until("the IME's done", |s| s.ti.iter().any(|e| e.starts_with("done")));
    assert_eq!(client.state.ti, ["commit fresh", "done 3"]);

    ti.disable();
    ti.commit();
    client.roundtrip();
    let ended = app.wait_json_where("text-input", |v| v["session"] == 0);
    assert_eq!(ended["window"], 0);
}

/// The keysym each key press typed, from the keymap and modifiers in effect.
fn typed(s: &Wl) -> Vec<u32> {
    keysyms(s, &s.presses)
}

fn keysyms(s: &Wl, presses: &[(u32, usize, u32, u32, u32)]) -> Vec<u32> {
    let ctx = xkb::Context::new(xkb::CONTEXT_NO_FLAGS);
    presses
        .iter()
        .map(|(key, keymap, depressed, locked, group)| {
            let keymap = xkb::Keymap::new_from_string(&ctx, s.keymaps[*keymap].clone(), xkb::KEYMAP_FORMAT_TEXT_V1, 0).unwrap();
            let mut state = xkb::State::new(&keymap);
            state.update_mask(*depressed, 0, *locked, 0, 0, *group);
            state.key_get_one_sym(xkb::Keycode::new(key + 8)).raw()
        })
        .collect()
}

/// Whether any key of `keymap` types `sym`.
fn keymap_has(keymap: &str, sym: u32) -> bool {
    let ctx = xkb::Context::new(xkb::CONTEXT_NO_FLAGS);
    let keymap = xkb::Keymap::new_from_string(&ctx, keymap.to_owned(), xkb::KEYMAP_FORMAT_TEXT_V1, 0).unwrap();
    (keymap.min_keycode().raw()..=keymap.max_keycode().raw()).any(|k| {
        let k = xkb::Keycode::new(k);
        (0..keymap.num_layouts_for_key(k)).any(|l| {
            (0..keymap.num_levels_for_key(k, l))
                .any(|v| keymap.key_get_syms_by_level(k, l, v).iter().any(|s| s.raw() == sym))
        })
    })
}

/// A compositor in its default layout, `us`, and a client with the keyboard.
fn start_typing(name: &str) -> (Compositor, App, Pattern, u32) {
    start_typing_with(name, "")
}

/// As [start_typing], with the XKB `options` in every layout.
fn start_typing_with(name: &str, options: &str) -> (Compositor, App, Pattern, u32) {
    let compositor = Compositor::start_with(name, |cmd| {
        cmd.env_remove("XKB_DEFAULT_LAYOUT").env_remove("XKB_DEFAULT_VARIANT").env("XKB_DEFAULT_OPTIONS", options);
    });
    let mut app = connect_ready(&compositor);
    app.sync();
    let (client, window) = focused_client(&compositor, &mut app);
    (compositor, app, client, window)
}

/// A new client with one window, which has the keyboard.
fn focused_client(compositor: &Compositor, app: &mut App) -> (Pattern, u32) {
    let (w, h) = (200, 100);
    let mut client = Pattern::connect(compositor, w, h);
    client.draw(&pattern(w, h, 0), [0, 0, w, h], false);
    let window = app.wait_json("toplevel")["id"].as_u64().unwrap() as u32;
    app.show(window, true);
    client.dispatch_until("keyboard focus", |s| s.keyboard_focus && !s.keymaps.is_empty());
    (client, window)
}

/// The next `n` key presses `client` gets: the keysym each typed, and whether Alt was held.
fn next_presses(client: &mut Pattern, n: usize) -> Vec<(u32, bool)> {
    client.state.presses.clear();
    client.dispatch_until("key presses", |s| s.presses.len() >= n);
    let alt = client.state.presses.iter().map(|p| p.2 & HELD_ALT != 0);
    typed(&client.state).into_iter().zip(alt).collect()
}

#[test]
fn altgr_types_its_level_without_alt() {
    let (_compositor, mut app, mut client, window) = start_typing("altgr");
    app.keyboard_layout("dk");
    app.key(window, KEY_RIGHTALT, true);
    app.modifiers(window, MOD_ALT);
    app.key(window, KEY_2, true);
    let presses = next_presses(&mut client, 2);
    assert_eq!(presses[1], (0x40, false), "AltGr+2 is @");
    app.key(window, KEY_2, false);
    app.key(window, KEY_RIGHTALT, false);
    app.modifiers(window, 0);
    app.key(window, KEY_2, true);
    assert_eq!(next_presses(&mut client, 1), [(0x32, false)], "a released AltGr stayed on");
}

#[test]
fn the_right_alt_is_alt_in_a_layout_without_altgr() {
    let (_compositor, mut app, mut client, window) = start_typing("right-alt");
    app.keyboard_layout("us");
    app.key(window, KEY_RIGHTALT, true);
    app.modifiers(window, MOD_ALT);
    app.key(window, KEY_2, true);
    assert_eq!(next_presses(&mut client, 2)[1], (0x32, true));
}

#[test]
fn the_left_alt_stays_on_beside_altgr() {
    let (_compositor, mut app, mut client, window) = start_typing("both-alts");
    app.keyboard_layout("dk");
    app.key(window, KEY_LEFTALT, true);
    app.modifiers(window, MOD_ALT);
    app.key(window, KEY_RIGHTALT, true);
    app.modifiers(window, MOD_ALT);
    app.key(window, KEY_2, true);
    assert_eq!(next_presses(&mut client, 3)[2], (0x40, true));

    // Android's Alt outlasts the left one while AltGr is held.
    app.key(window, KEY_2, false);
    app.key(window, KEY_LEFTALT, false);
    app.modifiers(window, MOD_ALT);
    app.key(window, KEY_2, true);
    assert_eq!(next_presses(&mut client, 1), [(0x40, false)]);
}

#[test]
fn text_typed_while_altgr_is_held_has_neither_it_nor_alt() {
    let (_compositor, mut app, mut client, window) = start_typing("text-altgr");
    app.keyboard_layout("dk");
    app.key(window, KEY_RIGHTALT, true);
    app.modifiers(window, MOD_ALT);
    next_presses(&mut client, 1);
    // "語" swaps the keymap, which AltGr outlasts.
    app.text(window, "2@語");
    assert_eq!(next_presses(&mut client, 3), [(0x32, false), (0x40, false), (0x0100_8a9e, false)]);
    app.key(window, KEY_2, true);
    assert_eq!(next_presses(&mut client, 1), [(0x40, false)], "AltGr was let go");
}

#[test]
fn text_typed_while_alt_is_on_keeps_it() {
    let (_compositor, mut app, mut client, window) = start_typing("text-alt");
    app.keyboard_layout("dk");
    app.modifiers(window, MOD_ALT);
    app.text(window, "2@語");
    assert_eq!(next_presses(&mut client, 3), [(0x32, true), (0x40, true), (0x0100_8a9e, true)]);
    client.roundtrip();
    assert_eq!(client.state.mods_depressed, HELD_ALT);
}

/// The key events `client` got since the last call, and the locks it has on.
fn since(app: &mut App, client: &mut Pattern) -> (Vec<(u32, u32)>, u32) {
    app.sync();
    client.roundtrip();
    (std::mem::take(&mut client.state.keys), client.state.mods_locked)
}

fn taps(keys: &[u32]) -> Vec<(u32, u32)> {
    keys.iter().flat_map(|k| [(*k, 1), (*k, 0)]).collect()
}

#[test]
fn a_locks_key_turns_it_on_and_off() {
    let (_compositor, mut app, mut client, window) = start_typing("locks");
    for (mods, keys, locked) in [
        (MOD_CAPS, &[KEY_CAPSLOCK][..], LOCKED_CAPS),
        (MOD_CAPS | MOD_SHIFT | MOD_CTRL, &[], LOCKED_CAPS),
        (MOD_NUM | MOD_SHIFT | MOD_CTRL, &[KEY_CAPSLOCK, KEY_NUMLOCK], LOCKED_NUM),
        (0, &[KEY_NUMLOCK], 0),
        (0, &[], 0),
    ] {
        app.modifiers(window, mods);
        assert_eq!(since(&mut app, &mut client), (taps(keys), locked), "for {mods:#b}");
    }
}

/// A client typing into its one text input, which is enabled: that and its session.
fn start_ime(app: &mut App, client: &mut Pattern) -> (ZwpTextInputV3, u64) {
    let ti = client.text_input();
    client.dispatch_until("the text input's enter", |s| s.ti_entered.is_some());
    ti.enable();
    ti.commit();
    client.roundtrip();
    let state = app.wait_json_where("text-input", |v| v["session"] != 0);
    (ti, state["session"].as_u64().unwrap())
}

/// A Wayland message holds 4096 bytes: a longer commit or preedit ended the client.
#[test]
fn a_long_ime_goes_in_parts() {
    let (_compositor, mut app, mut client, window) = start_typing("long-ime");
    let (ti, session) = start_ime(&mut app, &mut client);
    // The longest that go whole: 4083 bytes of commit and 4075 of preedit.
    let (most, preedit) = ("a".repeat(4083), "b".repeat(4075));
    app.send_json(json!({"type": "ime", "session": session, "serial": 1, "commit": most, "preedit": preedit}));
    app.sync();
    client.roundtrip();
    assert_eq!(client.state.ti, [format!("commit {most}"), format!("preedit {preedit} 4075 4075"), "done 1".into()]);

    client.state.ti.clear();
    let commit = "é語".repeat(1700);
    app.send_json(json!({"type": "ime", "session": session, "serial": 2, "deleteBefore": 2, "commit": commit, "preedit": "語".repeat(1400)}));
    app.key(window, KEY_A, true);
    app.sync();
    client.roundtrip();
    let events = &client.state.ti;
    let kinds: Vec<&str> = events.iter().map(|e| e.split(' ').next().unwrap()).collect();
    assert_eq!(kinds, ["delete", "commit", "done", "commit", "done", "commit", "preedit", "done"]);
    assert_eq!(events.iter().filter_map(|e| e.strip_prefix("commit ")).collect::<String>(), commit);
    assert_eq!(events[6], format!("preedit {} 4074 4074", "語".repeat(1358)));
    assert_eq!(client.state.keys, [(KEY_A, 1)]);
    ti.commit();
    client.roundtrip();
    app.wait_json_where("text-input", |v| v["applied"] == 2);
}

/// One that fills the client's socket is applied only when all of it is.
#[test]
fn a_long_ime_waits_for_a_busy_client() {
    let (compositor, mut app, mut client, window) = start_typing("busy-ime");
    let (ti, session) = start_ime(&mut app, &mut client);
    let commit = "a".repeat(600_000);
    let committed = |c: &Pattern| c.state.ti.iter().filter_map(|e| e.strip_prefix("commit ")).map(str::len).sum::<usize>();
    app.send_json(json!({"type": "ime", "session": session, "serial": 1, "commit": commit}));
    app.key(window, KEY_A, true);
    app.sync();
    ti.set_surrounding_text("part".into(), 4, 4);
    ti.commit();
    client.conn.flush().unwrap();
    assert_eq!(app.wait_json_where("text-input", |v| v["text"] == "part")["applied"], 0);
    client.dispatch_until("the key after it", |s| s.keys == [(KEY_A, 1)]);
    assert_eq!(committed(&client), 600_000);
    ti.commit();
    client.roundtrip();
    app.wait_json_where("text-input", |v| v["applied"] == 1);

    // A new connection counts its serials anew: the rest of the old one's edit doesn't get there.
    client.state.ti.clear();
    app.send_json(json!({"type": "ime", "session": session, "serial": 2, "commit": commit}));
    app.sync();
    let mut app = connect_ready(&compositor);
    app.sync();
    client.roundtrip();
    ti.set_surrounding_text("new".into(), 3, 3);
    ti.commit();
    client.roundtrip();
    assert_eq!(app.wait_json_where("text-input", |v| v["text"] == "new")["applied"], 0);
    assert!(committed(&client) < 600_000);
}

/// GTK queues a key but takes a `done` as it reads it.
#[test]
fn an_ime_after_a_key_waits_until_its_client_has_read_that() {
    let (_compositor, mut app, mut client, window) = start_typing("ime-after-key");
    let (_ti, session) = start_ime(&mut app, &mut client);
    client.state.unanswered = Some(vec![]);
    app.send_json(json!({"type": "ime", "session": session, "serial": 1, "commit": "one"}));
    app.key(window, KEY_A, true);
    app.key(window, KEY_A, false);
    for (serial, commit) in [(2, "two"), (3, "three")] {
        app.send_json(json!({"type": "ime", "session": session, "serial": serial, "commit": commit}));
    }
    app.key(window, KEY_2, true);
    client.dispatch_until("a ping", |s| s.unanswered != Some(vec![]));
    assert_eq!(client.state.ti, ["commit one", "done 1"], "nothing came before it");
    assert_eq!(client.state.keys, [(KEY_A, 1), (KEY_A, 0)]);

    let pings = client.state.unanswered.take().unwrap();
    client.wm_base.pong(pings[0]);
    client.dispatch_until("the last key", |s| s.keys.last() == Some(&(KEY_2, 1)));
    assert_eq!(client.state.ti[2..], ["commit two", "done 1", "commit three", "done 1"]);
}

#[test]
fn an_ime_doesnt_wait_forever_for_an_answer() {
    let (_compositor, mut app, mut client, window) = start_typing("no-pong");
    let (_ti, session) = start_ime(&mut app, &mut client);
    client.state.unanswered = Some(vec![]);
    for serial in 1..=2 {
        app.key(window, KEY_A, true);
        app.key(window, KEY_A, false);
        app.send_json(json!({"type": "ime", "session": session, "serial": serial, "commit": "a"}));
    }
    client.dispatch_until("both edits", |s| s.ti.len() == 4);
    assert_eq!(client.state.unanswered.as_ref().unwrap().len(), 1);
    assert_eq!(client.state.keys.len(), 4);
}

/// More key presses than a client's socket holds, to one that isn't reading for the moment.
#[test]
fn a_long_text_waits_for_a_busy_client_and_keeps_its_place() {
    let (_compositor, mut app, mut client, window) = start_typing("long-text");
    app.text(window, &"a".repeat(20_000));
    app.key(window, KEY_2, true);
    app.key(window, KEY_2, false);
    app.keyboard_layout("dk");
    app.text(window, &("å".repeat(3) + "語"));
    app.key(window, KEY_KP7, true);
    app.sync();
    client.dispatch_until("the last key", |s| s.keys.last() == Some(&(KEY_KP7, 1)));
    let keys: Vec<u32> = client.state.presses.iter().map(|p| p.0).collect();
    let (text, after) = keys.split_at(20_000);
    assert!(text.iter().all(|k| *k == KEY_A));
    assert_eq!((after[0], after.last()), (KEY_2, Some(&KEY_KP7)));
    assert_eq!(keysyms(&client.state, &client.state.presses[20_001..20_005]), [0xe5, 0xe5, 0xe5, 0x0100_8a9e]);
    assert_eq!(client.state.keymaps.len(), 4, "us, dk, dk with one more, dk");
    assert_eq!(client.state.keymaps[1], client.state.keymaps[3]);
}

/// A client that reads no more costs the others a wait, not their input.
#[test]
fn a_long_text_to_a_hung_client_ends() {
    let (compositor, mut app, mut hung, a) = start_typing("hung-text");
    let (mut other, b) = focused_client(&compositor, &mut app);
    app.show(a, true);
    app.text(a, &("語".to_owned() + &"a".repeat(20_000)));
    app.show(b, true);
    app.key(b, KEY_A, true);
    other.dispatch_until("the next window's key", |s| s.keys.contains(&(KEY_A, 1)));
    assert_eq!(other.state.keymaps.first(), other.state.keymaps.last(), "the layout's keymap is back");
    hung.dispatch_until("the text it has", |s| !s.keyboard_focus);
    assert!(hung.state.presses.len() < 20_000);
}

#[test]
fn a_long_text_outlives_its_connection_but_what_waited_for_it_doesnt() {
    let (compositor, mut app, mut client, window) = start_typing("text-reconnect");
    app.text(window, &"a".repeat(20_000));
    app.key(window, KEY_2, true);
    app.sync();
    drop(app);
    let mut app = connect_ready(&compositor);
    app.key(window, KEY_KP7, true);
    client.dispatch_until("the new connection's key", |s| s.keys.last() == Some(&(KEY_KP7, 1)));
    let keys: Vec<u32> = client.state.presses.iter().map(|p| p.0).collect();
    assert_eq!((keys.len(), keys[19_999..].to_vec()), (20_001, vec![KEY_A, KEY_KP7]));
}

#[test]
fn a_long_text_ends_with_its_client() {
    let (compositor, mut app, client, a) = start_typing("gone-text");
    let (mut other, b) = focused_client(&compositor, &mut app);
    app.show(a, true);
    app.text(a, &("語".to_owned() + &"a".repeat(20_000)));
    app.show(b, true);
    app.key(b, KEY_A, true);
    app.sync();
    assert!(!other.state.keys.contains(&(KEY_A, 1)));
    let started = Instant::now();
    drop(client);
    other.dispatch_until("the next window's key", |s| s.keys.contains(&(KEY_A, 1)));
    assert!(started.elapsed() < Duration::from_secs(3), "it waited for a client that's gone");
    assert_eq!(other.state.keymaps.first(), other.state.keymaps.last(), "the layout's keymap is back");
}

/// The characters outnumber the keymap's unused keycodes.
#[test]
fn text_with_many_characters_the_keymap_lacks_types_them_all() {
    let (_compositor, mut app, mut client, window) = start_typing("many-missing");
    let text: String = ('一'..).step_by(7).take(400).collect();
    app.text(window, &text);
    app.text(window, "a");
    let presses: Vec<u32> = next_presses(&mut client, 401).into_iter().map(|(sym, _)| sym).collect();
    let unicode = |c: char| 0x0100_0000 + c as u32;
    assert_eq!(presses, text.chars().map(unicode).chain([0x61]).collect::<Vec<u32>>());
    client.dispatch_until("the layout's keymap", |s| s.keymaps.last() == s.keymaps.first());
}

#[test]
fn a_locks_key_that_is_another_key_isnt_tapped() {
    for option in ["ctrl:nocaps", "caps:escape", "caps:ctrl_modifier", "caps:escape_shifted_capslock"] {
        let (_compositor, mut app, mut client, window) = start_typing_with(&format!("no-lock-{}", &option[5..]), option);
        // Shift's own key too, as it may be what puts the lock on Caps Lock's.
        app.modifiers(window, MOD_CAPS);
        app.key(window, KEY_LEFTSHIFT, true);
        app.modifiers(window, MOD_CAPS | MOD_SHIFT);
        app.key(window, KEY_LEFTSHIFT, false);
        app.modifiers(window, MOD_CAPS | MOD_NUM);
        assert_eq!(since(&mut app, &mut client), (taps(&[KEY_LEFTSHIFT, KEY_NUMLOCK]), LOCKED_NUM), "{option}");
    }
    let (_compositor, mut app, mut client, window) = start_typing("no-lock-layout");
    for variant in [("us", "colemak"), ("de", "neo")] {
        app.keyboard_variant(variant.0, variant.1);
        app.modifiers(window, MOD_CAPS);
        assert_eq!(since(&mut app, &mut client), (vec![], 0), "{variant:?}");
    }
    app.modifiers(window, MOD_CAPS | MOD_NUM);
    assert_eq!(since(&mut app, &mut client), (vec![], 0), "Num Lock's key is Tab in Neo");
}

#[test]
fn a_lock_the_guest_turned_on_its_own_way_stays() {
    let (_compositor, mut app, mut client, window) = start_typing_with("own-lock", "caps:escape_shifted_capslock");
    app.key(window, KEY_LEFTSHIFT, true);
    app.key(window, KEY_CAPSLOCK, true);
    app.key(window, KEY_CAPSLOCK, false);
    app.modifiers(window, MOD_CAPS | MOD_SHIFT);
    app.key(window, KEY_LEFTSHIFT, false);
    app.modifiers(window, MOD_CAPS);
    assert_eq!(since(&mut app, &mut client).1, LOCKED_CAPS);
    // Android's goes off with the key that is Escape here.
    app.modifiers(window, 0);
    app.modifiers(window, MOD_SHIFT);
    assert_eq!(since(&mut app, &mut client), (vec![], LOCKED_CAPS));
}

#[test]
fn a_locks_key_that_shift_makes_another_waits_for_it() {
    let (_compositor, mut app, mut client, window) = start_typing_with("shifted-num", "keypad:pointerkeys");
    app.modifiers(window, MOD_SHIFT);
    app.modifiers(window, MOD_SHIFT | MOD_NUM);
    assert_eq!(since(&mut app, &mut client), (vec![], 0));
    app.modifiers(window, MOD_NUM);
    app.modifiers(window, MOD_NUM);
    assert_eq!(since(&mut app, &mut client), (taps(&[KEY_NUMLOCK]), LOCKED_NUM));
}

#[test]
fn a_layout_change_keeps_the_locks_and_modifiers() {
    let (_compositor, mut app, mut client, window) = start_typing("layout-locks");
    app.modifiers(window, MOD_CTRL | MOD_CAPS | MOD_NUM);
    client.dispatch_until("the locks and Ctrl", |s| s.mods_locked.count_ones() == 2 && s.mods_depressed != 0);
    let held = client.state.mods_depressed;
    app.keyboard_layout("de");
    app.key(window, KEY_A, true);
    app.key(window, KEY_KP7, true);
    let presses: Vec<u32> = next_presses(&mut client, 2).into_iter().map(|(sym, _)| sym).collect();
    assert_eq!(presses, [0x41, 0xffb7], "A and KP_7");
    assert_eq!(client.state.mods_depressed, held, "Ctrl was let go");
}

#[test]
fn a_lock_follows_android_into_and_out_of_a_layout_without_its_key() {
    let (_compositor, mut app, mut client, window) = start_typing("layout-lock-keys");
    app.modifiers(window, MOD_CAPS | MOD_NUM);
    since(&mut app, &mut client);
    app.keyboard_variant("us", "colemak");
    assert_eq!(since(&mut app, &mut client), (vec![], LOCKED_NUM), "Caps Lock was left on, with no key to turn it off");
    app.keyboard_layout("de");
    assert_eq!(since(&mut app, &mut client), (vec![], LOCKED_CAPS | LOCKED_NUM));
    app.keyboard_variant("us", "colemak");
    app.modifiers(window, MOD_NUM);
    app.keyboard_layout("de");
    assert_eq!(since(&mut app, &mut client), (vec![], LOCKED_NUM), "Caps Lock came back after Android let go of it");
}

#[test]
fn a_layout_change_keeps_a_lock_the_guest_turned_on_its_own_way() {
    let (_compositor, mut app, mut client, window) = start_typing_with("layout-own-lock", "caps:escape_shifted_capslock");
    app.key(window, KEY_LEFTSHIFT, true);
    app.key(window, KEY_CAPSLOCK, true);
    app.key(window, KEY_CAPSLOCK, false);
    app.key(window, KEY_LEFTSHIFT, false);
    app.modifiers(window, 0);
    app.keyboard_layout("de");
    assert_eq!(since(&mut app, &mut client).1, LOCKED_CAPS);
}

#[test]
fn a_held_right_alt_means_what_the_new_layout_says() {
    let (_compositor, mut app, mut client, window) = start_typing("layout-altgr");
    app.key(window, KEY_RIGHTALT, true);
    app.modifiers(window, MOD_ALT);
    app.keyboard_layout("dk");
    app.key(window, KEY_2, true);
    assert_eq!(next_presses(&mut client, 2)[1], (0x40, false));
    app.key(window, KEY_2, false);
    app.keyboard_layout("us");
    app.key(window, KEY_2, true);
    assert_eq!(next_presses(&mut client, 1), [(0x32, true)]);
}

#[test]
fn a_late_release_leaves_the_keyboard_where_it_went() {
    let (compositor, mut app, mut first, a) = start_typing("late-release");
    app.key(a, KEY_A, true);
    first.dispatch_until("the key press", |s| s.keys == [(KEY_A, 1)]);
    let (mut second, b) = focused_client(&compositor, &mut app);
    let mut stays = |app: &mut App, second: &mut Pattern| {
        app.key(a, KEY_A, false);
        app.sync();
        first.roundtrip();
        second.roundtrip();
        assert_eq!((first.state.keyboard_focus, second.state.keyboard_focus), (false, true));
        assert_eq!(first.state.keys, [(KEY_A, 1), (KEY_A, 0)]);
    };
    stays(&mut app, &mut second);
    app.key(b, KEY_A, true);
    second.dispatch_until("the key press", |s| s.keys == [(KEY_A, 1)]);
    stays(&mut app, &mut second);
    assert_eq!(second.state.keys, [(KEY_A, 1)], "the first window's release let go of the second's key");
    app.key(b, KEY_A, false);
    second.dispatch_until("the key's own release", |s| s.keys == [(KEY_A, 1), (KEY_A, 0)]);
}

#[test]
fn a_late_release_of_altgr_leaves_the_next_windows_on() {
    let (compositor, mut app, mut first, a) = start_typing("late-altgr");
    app.keyboard_layout("dk");
    app.key(a, KEY_RIGHTALT, true);
    app.modifiers(a, MOD_ALT);
    next_presses(&mut first, 1);
    let (mut second, b) = focused_client(&compositor, &mut app);
    app.key(b, KEY_RIGHTALT, true);
    app.key(a, KEY_RIGHTALT, false);
    app.modifiers(b, MOD_ALT);
    app.key(b, KEY_2, true);
    assert_eq!(next_presses(&mut second, 2)[1], (0x40, false));
}

/// A held key whose toplevel moves to another window goes up for both windows: Android's focus,
/// and so the window the release names, may follow or not.
#[test]
fn a_key_held_while_its_toplevel_changes_windows_is_let_go() {
    let mut host = DialogHost::start("held-reparented");
    let parent = host.client.toplevel.clone();
    let dialog = host.client.dialog(&parent, 60, 40, 3);
    let main = host.window;
    let id = host.app.wait_json_where("toplevel", |v| v["parent"] == main)["id"].as_u64().unwrap() as u32;
    host.settle();
    let mut held = |pressed_for: u32, new_parent: Option<&XdgToplevel>, released_for: u32| {
        host.app.show(pressed_for, true);
        host.app.key(pressed_for, KEY_A, true);
        host.client.dispatch_until("the key press", |s| s.keys == [(KEY_A, 1)]);
        assert_eq!(host.client.state.keyboard_surface.as_ref(), Some(&dialog.surface));
        dialog.toplevel.set_parent(new_parent);
        host.settle();
        assert_eq!(host.client.state.keys, [(KEY_A, 1)]);
        host.app.key(released_for, KEY_A, false);
        host.settle();
        assert_eq!(std::mem::take(&mut host.client.state.keys), [(KEY_A, 1), (KEY_A, 0)], "released for {released_for}");
    };
    // Out of its parent's window and back in, each time let go for the one and then for the other.
    held(main, None, main);
    held(id, Some(&parent), id);
    held(main, None, id);
    held(id, Some(&parent), main);
}

/// Android's Alt doesn't change as the dialog goes, so the app sends no MODIFIERS for the next key.
#[test]
fn a_modifier_held_while_a_dialog_closes_stays_on() {
    let mut host = DialogHost::start("held-dialog-closes");
    let (window, main) = (host.window, host.client.surface.clone());
    let outer = host.dialog(60, 40);
    let inner = host.client.dialog(&outer.toplevel, 40, 30, 4);
    host.settle();
    host.app.key(window, KEY_LEFTALT, true);
    host.app.modifiers(window, MOD_ALT);
    next_presses(&mut host.client, 1);
    for (dialog, below) in [(&inner, &outer.surface), (&outer, &main)] {
        dialog.toplevel.destroy();
        dialog.xdg_surface.destroy();
        dialog.surface.destroy();
        host.settle();
        assert_eq!(host.client.state.keyboard_surface.as_ref(), Some(below));
        host.app.key(window, KEY_2, true);
        assert_eq!(next_presses(&mut host.client, 1), [(0x32, true)]);
        host.app.key(window, KEY_2, false);
    }
    host.app.key(window, KEY_LEFTALT, false);
    host.app.modifiers(window, 0);
    host.settle();
    assert_eq!(host.client.state.mods_depressed, 0);
}

#[test]
fn keys_for_a_window_that_doesnt_exist_reach_nobody() {
    let (_compositor, mut app, mut client, window) = start_typing("no-window");
    let gone = window + 1000;
    app.key(gone, KEY_A, true);
    app.key(gone, KEY_A, false);
    app.modifiers(gone, MOD_CTRL | MOD_CAPS);
    app.text(gone, "a");
    app.key(window, KEY_2, true);
    client.dispatch_until("the window's own key", |s| s.keys.contains(&(KEY_2, 1)));
    assert_eq!(client.state.keys, [(KEY_2, 1)]);
    assert_eq!((client.state.mods_depressed, client.state.mods_locked), (0, 0));
}

#[test]
fn text_becomes_key_presses_in_the_guests_layout() {
    let (_compositor, mut app, mut client, window) = start_typing("typing");

    // "語" isn't in the layout: it's typed through a keymap with it, and the layout's comes back.
    // BEL, a control character, is dropped.
    let cjk = 0x0100_8a9e;
    app.send_json(json!({"type": "text", "window": window, "text": "hI!\n語a\u{7}"}));
    client.dispatch_until("six key presses", |s| s.presses.len() == 6);
    client.roundtrip();
    assert_eq!(typed(&client.state), [0x68, 0x49, 0x21, 0xff0d, cjk, 0x61]);
    assert!(keymap_has(&client.state.keymaps[client.state.presses[4].1], cjk));
    let last = client.state.keymaps.last().unwrap();
    assert!(!keymap_has(last, cjk), "the layout's keymap wasn't restored");
    assert_eq!(client.state.mods_depressed, 0, "a typed character's modifiers stayed");

    // Caps Lock and a held Ctrl from MODIFIERS outlast the keymap swaps: Ctrl types with the character.
    let w32 = window.to_be_bytes();
    app.send_binary(0x31, &[&w32, &[1 << 1 | 1 << 4]]);
    client.dispatch_until("caps lock and ctrl", |s| s.mods_locked != 0 && s.mods_depressed != 0);
    client.roundtrip();
    let (held, locked) = (client.state.mods_depressed, client.state.mods_locked);
    let n = client.state.presses.len();
    app.send_json(json!({"type": "text", "window": window, "text": "語"}));
    client.dispatch_until("a key press", |s| s.presses.len() == n + 1);
    client.roundtrip();
    assert_eq!(client.state.presses[n].2 & held, held, "Ctrl was let go for the press");
    assert_eq!(client.state.presses[n].3, locked, "Caps Lock was let go for the press");
    assert_eq!((client.state.mods_depressed, client.state.mods_locked), (held, locked));
    app.send_binary(0x31, &[&w32, &[0]]);
    client.dispatch_until("no modifiers", |s| s.mods_locked == 0 && s.mods_depressed == 0);
    client.roundtrip();

    // The guest's layout: "z" is on the Y key in German.
    const KEY_Y: u32 = 21;
    app.send_json(json!({"type": "keyboard-layout", "layout": "de", "variant": ""}));
    let n = client.state.presses.len();
    app.send_json(json!({"type": "text", "window": window, "text": "z"}));
    client.dispatch_until("a key press", |s| s.presses.len() == n + 1);
    assert_eq!(client.state.presses[n].0, KEY_Y);
    // One that doesn't compile keeps it.
    app.send_json(json!({"type": "keyboard-layout", "layout": "no-such-layout", "variant": ""}));
    app.send_json(json!({"type": "text", "window": window, "text": "z"}));
    client.dispatch_until("a key press", |s| s.presses.len() == n + 2);
    assert_eq!(client.state.presses[n + 1].0, KEY_Y);
}

/// Not a test on its own: the Wayland client the launch and tab tests
/// start, when `PNC_CHILD` names its app id. It activates with
/// `XDG_ACTIVATION_TOKEN` between its first commit and its first buffer, as
/// the apps tried do, and exits when closed.
#[test]
fn wayland_child() {
    let Ok(app_id) = std::env::var("PNC_CHILD") else { return };
    let token = std::env::var("XDG_ACTIVATION_TOKEN").unwrap_or_default();
    let same = !token.is_empty() && std::env::var("DESKTOP_STARTUP_ID").is_ok_and(|d| d == token);
    let tab = std::env::var("POCKETNIX_TAB").unwrap_or_default();
    let conn = Connection::connect_to_env().unwrap();
    let (globals, mut queue) = registry_queue_init::<ChildWl>(&conn).unwrap();
    let qh = queue.handle();
    let compositor: WlCompositor = globals.bind(&qh, 4..=6, ()).unwrap();
    let shm: WlShm = globals.bind(&qh, 1..=1, ()).unwrap();
    let wm_base: XdgWmBase = globals.bind(&qh, 1..=6, ()).unwrap();
    let activation: XdgActivationV1 = globals.bind(&qh, 1..=1, ()).unwrap();
    let surface = compositor.create_surface(&qh, ());
    let xdg_surface = wm_base.get_xdg_surface(&surface, &qh, ());
    let toplevel = xdg_surface.get_toplevel(&qh, ());
    toplevel.set_app_id(app_id);
    toplevel.set_title(format!("tab={tab} token={same}"));
    surface.commit();
    let mut state = ChildWl::default();
    while state.configure.is_none() {
        queue.blocking_dispatch(&mut state).unwrap();
    }
    xdg_surface.ack_configure(state.configure.take().unwrap());
    if !token.is_empty() && std::env::var_os("PNC_CHILD_NO_TOKEN").is_none() {
        activation.activate(token, &surface);
    }
    let (w, h) = (100, 50);
    // SAFETY: memfd_create with a valid C string.
    let fd = unsafe { libc::memfd_create(c"child".as_ptr(), libc::MFD_CLOEXEC) };
    // SAFETY: a fresh descriptor we own.
    let file = std::fs::File::from(unsafe { OwnedFd::from_raw_fd(fd) });
    file.write_all_at(&pattern(w, h, 5), 0).unwrap();
    let pool = shm.create_pool(file.as_fd(), w * h * 4, &qh, ());
    let buffer = pool.create_buffer(0, w, h, w * 4, wl_shm::Format::Argb8888, &qh, ());
    surface.attach(Some(&buffer), 0, 0);
    surface.damage_buffer(0, 0, w, h);
    surface.commit();
    while !state.closed {
        if queue.blocking_dispatch(&mut state).is_err() {
            break;
        }
    }
}

#[derive(Default)]
struct ChildWl {
    configure: Option<u32>,
    closed: bool,
}

impl Dispatch<WlRegistry, GlobalListContents> for ChildWl {
    fn event(_: &mut Self, _: &WlRegistry, _: <WlRegistry as wayland_client::Proxy>::Event, _: &GlobalListContents, _: &Connection, _: &QueueHandle<Self>) {}
}

wayland_client::delegate_noop!(ChildWl: ignore WlCompositor);
wayland_client::delegate_noop!(ChildWl: ignore WlShm);
wayland_client::delegate_noop!(ChildWl: ignore WlShmPool);
wayland_client::delegate_noop!(ChildWl: ignore WlBuffer);
wayland_client::delegate_noop!(ChildWl: ignore WlSurface);
wayland_client::delegate_noop!(ChildWl: ignore XdgActivationV1);

impl Dispatch<XdgWmBase, ()> for ChildWl {
    fn event(_: &mut Self, base: &XdgWmBase, event: xdg_wm_base::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        if let xdg_wm_base::Event::Ping { serial } = event {
            base.pong(serial);
        }
    }
}

impl Dispatch<XdgSurface, ()> for ChildWl {
    fn event(state: &mut Self, _: &XdgSurface, event: xdg_surface::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        if let xdg_surface::Event::Configure { serial } = event {
            state.configure = Some(serial);
        }
    }
}

impl Dispatch<XdgToplevel, ()> for ChildWl {
    fn event(state: &mut Self, _: &XdgToplevel, event: xdg_toplevel::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        if let xdg_toplevel::Event::Close = event {
            state.closed = true;
        }
    }
}

impl Dispatch<WlRegistry, GlobalListContents> for Wl {
    fn event(_: &mut Self, _: &WlRegistry, _: <WlRegistry as wayland_client::Proxy>::Event, _: &GlobalListContents, _: &Connection, _: &QueueHandle<Self>) {}
}

wayland_client::delegate_noop!(Wl: ignore WlCompositor);
wayland_client::delegate_noop!(Wl: ignore WlShm);
wayland_client::delegate_noop!(Wl: ignore WlShmPool);
wayland_client::delegate_noop!(Wl: ignore WlBuffer);
wayland_client::delegate_noop!(Wl: ignore WlSurface);
wayland_client::delegate_noop!(Wl: ignore WlRegion);

impl Dispatch<XdgWmBase, ()> for Wl {
    fn event(state: &mut Self, base: &XdgWmBase, event: xdg_wm_base::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        if let xdg_wm_base::Event::Ping { serial } = event {
            match &mut state.unanswered {
                Some(pings) => pings.push(serial),
                None => base.pong(serial),
            }
        }
    }
}

impl Dispatch<XdgSurface, ()> for Wl {
    fn event(state: &mut Self, _: &XdgSurface, event: xdg_surface::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        if let xdg_surface::Event::Configure { serial } = event {
            state.configure = Some(serial);
        }
    }
}

impl Dispatch<XdgSurface, u32> for Wl {
    fn event(state: &mut Self, _: &XdgSurface, event: xdg_surface::Event, _: &u32, _: &Connection, _: &QueueHandle<Self>) {
        if let xdg_surface::Event::Configure { serial } = event {
            state.popup_configure = Some(serial);
        }
    }
}

impl Dispatch<XdgPopup, ()> for Wl {
    fn event(state: &mut Self, _: &XdgPopup, event: xdg_popup::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        match event {
            xdg_popup::Event::Configure { x, y, width, height } => state.popup_geometry = Some((x, y, width, height)),
            xdg_popup::Event::PopupDone => state.popup_done = true,
            _ => {}
        }
    }
}

wayland_client::delegate_noop!(Wl: ignore WlDataDeviceManager);
wayland_client::delegate_noop!(Wl: ignore WlDataOffer);
wayland_client::delegate_noop!(Wl: ignore WlSubcompositor);
wayland_client::delegate_noop!(Wl: ignore WlSubsurface);
wayland_client::delegate_noop!(Wl: ignore XdgPositioner);

impl Dispatch<XdgToplevel, ()> for Wl {
    fn event(state: &mut Self, _: &XdgToplevel, event: xdg_toplevel::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        match event {
            xdg_toplevel::Event::Configure { width, height, states } => {
                state.size = (width, height);
                state.states = states.chunks(4).map(|c| u32::from_ne_bytes(c.try_into().unwrap())).collect();
            }
            xdg_toplevel::Event::ConfigureBounds { width, height } => state.bounds = Some((width, height)),
            _ => {}
        }
    }
}

impl Dispatch<XdgSurface, Tag> for Wl {
    fn event(state: &mut Self, surface: &XdgSurface, event: xdg_surface::Event, _: &Tag, _: &Connection, _: &QueueHandle<Self>) {
        if let xdg_surface::Event::Configure { serial } = event {
            state.dialog_configure.insert(surface.clone(), serial);
        }
    }
}

impl Dispatch<XdgToplevel, Tag> for Wl {
    fn event(state: &mut Self, _: &XdgToplevel, event: xdg_toplevel::Event, _: &Tag, _: &Connection, _: &QueueHandle<Self>) {
        match event {
            xdg_toplevel::Event::Configure { width, height, .. } => state.dialog_sizes.push((width, height)),
            xdg_toplevel::Event::ConfigureBounds { width, height } => state.dialog_bounds = Some((width, height)),
            _ => {}
        }
    }
}

wayland_client::delegate_noop!(Wl: ignore XdgWmDialogV1);
wayland_client::delegate_noop!(Wl: ignore XdgDialogV1);

impl Dispatch<WlCallback, ()> for Wl {
    fn event(state: &mut Self, _: &WlCallback, event: wl_callback::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        if let wl_callback::Event::Done { .. } = event {
            state.frames += 1;
        }
    }
}

impl Dispatch<WlSeat, ()> for Wl {
    fn event(state: &mut Self, seat: &WlSeat, event: wl_seat::Event, _: &(), _: &Connection, qh: &QueueHandle<Self>) {
        if let wl_seat::Event::Capabilities { capabilities: WEnum::Value(caps) } = event {
            if caps.contains(wl_seat::Capability::Pointer) {
                seat.get_pointer(qh, ());
            }
            if caps.contains(wl_seat::Capability::Keyboard) {
                seat.get_keyboard(qh, ());
            }
            if caps.contains(wl_seat::Capability::Touch) && !state.has_touch {
                seat.get_touch(qh, ());
                state.has_touch = true;
            }
        }
    }
}

impl Dispatch<WlTouch, ()> for Wl {
    fn event(state: &mut Self, _: &WlTouch, event: wl_touch::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        match event {
            wl_touch::Event::Down { surface, id, x, y, serial, .. } => {
                state.touch.push(format!("down {id} {x} {y}"));
                state.touch_serials.push(serial);
                state.touch_surfaces.push(surface);
            }
            wl_touch::Event::Motion { id, x, y, .. } => state.touch.push(format!("motion {id} {x} {y}")),
            wl_touch::Event::Up { id, .. } => state.touch.push(format!("up {id}")),
            wl_touch::Event::Frame => state.touch.push("frame".into()),
            wl_touch::Event::Cancel => state.touch.push("cancel".into()),
            _ => {}
        }
    }
}

wayland_client::delegate_noop!(Wl: ignore ZwpTextInputManagerV3);

impl Dispatch<ZwpTextInputV3, ()> for Wl {
    fn event(state: &mut Self, _: &ZwpTextInputV3, event: zwp_text_input_v3::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        match event {
            zwp_text_input_v3::Event::Enter { surface } => state.ti_entered = Some(surface),
            zwp_text_input_v3::Event::Leave { .. } => state.ti_entered = None,
            zwp_text_input_v3::Event::PreeditString { text, cursor_begin, cursor_end } => {
                state.ti.push(format!("preedit {} {cursor_begin} {cursor_end}", text.unwrap_or_default()))
            }
            zwp_text_input_v3::Event::CommitString { text } => state.ti.push(format!("commit {}", text.unwrap_or_default())),
            zwp_text_input_v3::Event::DeleteSurroundingText { before_length, after_length } => {
                state.ti.push(format!("delete {before_length} {after_length}"))
            }
            zwp_text_input_v3::Event::Done { serial } => state.ti.push(format!("done {serial}")),
            _ => {}
        }
    }
}

/// Takes whatever is dragged over it, as a copy.
impl Dispatch<WlDataDevice, ()> for Wl {
    fn event(state: &mut Self, _: &WlDataDevice, event: wl_data_device::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        state.dnd.push(match event {
            wl_data_device::Event::DataOffer { id } => {
                state.drag_offer = Some(id);
                return;
            }
            wl_data_device::Event::Enter { serial, .. } => {
                let offer = state.drag_offer.as_ref().unwrap();
                offer.accept(serial, Some("text/plain".into()));
                offer.set_actions(DndAction::Copy, DndAction::Copy);
                "enter"
            }
            wl_data_device::Event::Motion { .. } => "motion",
            wl_data_device::Event::Drop => "drop",
            wl_data_device::Event::Leave => "leave",
            _ => return,
        });
    }

    wayland_client::event_created_child!(Wl, WlDataDevice, [wl_data_device::EVT_DATA_OFFER_OPCODE => (WlDataOffer, ())]);
}

impl Dispatch<WlDataSource, ()> for Wl {
    fn event(state: &mut Self, _: &WlDataSource, event: wl_data_source::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        match event {
            wl_data_source::Event::Cancelled => state.dnd.push("cancelled"),
            wl_data_source::Event::DndDropPerformed => state.dnd.push("drop performed"),
            _ => {}
        }
    }
}

impl Dispatch<WlPointer, ()> for Wl {
    fn event(state: &mut Self, _: &WlPointer, event: wl_pointer::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        match event {
            wl_pointer::Event::Enter { surface, surface_x, surface_y, .. } => {
                state.pointer.push(format!("enter {surface_x} {surface_y}"));
                state.pointer_surface = Some(surface);
            }
            wl_pointer::Event::Button { button, state: WEnum::Value(s), .. } => {
                state.pointer.push(format!("button {button} {}", s as u32))
            }
            wl_pointer::Event::Motion { .. } => state.pointer.push("motion".into()),
            wl_pointer::Event::Leave { .. } => state.pointer.push("leave".into()),
            wl_pointer::Event::Axis { axis: WEnum::Value(a), value, .. } => {
                state.pointer.push(format!("axis {} {value}", a as u32))
            }
            wl_pointer::Event::Frame => state.pointer.push("frame".into()),
            _ => {}
        }
    }
}

impl Dispatch<WlKeyboard, ()> for Wl {
    fn event(state: &mut Self, _: &WlKeyboard, event: wl_keyboard::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        match event {
            wl_keyboard::Event::Enter { surface, .. } => {
                state.keyboard_focus = true;
                state.keyboard_surface = Some(surface);
            }
            wl_keyboard::Event::Leave { .. } => {
                state.keyboard_focus = false;
                state.keyboard_surface = None;
            }
            wl_keyboard::Event::Key { key, state: WEnum::Value(s), .. } => {
                state.keys.push((key, s as u32));
                if s == wl_keyboard::KeyState::Pressed {
                    let keymap = state.keymaps.len().saturating_sub(1);
                    state.presses.push((key, keymap, state.mods_depressed, state.mods_locked, state.group));
                }
            }
            wl_keyboard::Event::Modifiers { mods_depressed, mods_locked, group, .. } => {
                state.mods_depressed = mods_depressed;
                state.mods_locked = mods_locked;
                state.group = group;
            }
            wl_keyboard::Event::Keymap { fd, size, .. } => {
                let mut buf = vec![0; size as usize];
                std::fs::File::from(fd).read_exact_at(&mut buf, 0).unwrap();
                let text = String::from_utf8(buf).unwrap();
                state.keymaps.push(text.trim_end_matches('\0').to_owned());
            }
            _ => {}
        }
    }
}

// Per-window video: docs/gui-protocol.md, "Video commits". Run them all with `per_window_video`.

/// Runs `$POCKETNIX_VIDEO_ENCODER`, which `nix/compositor.nix` sets where these tests run. Elsewhere
/// they can't run, and say so.
fn encoder_path() -> Option<PathBuf> {
    let path = std::env::var_os("POCKETNIX_VIDEO_ENCODER").map(PathBuf::from);
    if path.is_none() {
        eprintln!("POCKETNIX_VIDEO_ENCODER isn't set: skipping");
    }
    path
}

fn video_compositor(name: &str, encoder: &Path) -> Compositor {
    Compositor::start_with(name, |cmd| {
        cmd.arg("--video-encoder").arg(encoder);
    })
}

/// How many frames `moving_blocks` takes to come round.
const BLOCK_FRAMES: u32 = 18;

/// A picture in big blocks of colour that move sideways, so every row changes and none is a scroll.
fn moving_blocks(width: i32, height: i32, frame: u32) -> Vec<u8> {
    let mut out = Vec::with_capacity((width * height * 4) as usize);
    for y in 0..height as u32 {
        for x in 0..width as u32 {
            let (r, g, b) = match ((x + frame * 8) / 48 + y / 48) % 3 {
                0 => (220, 40, 40),
                1 => (40, 200, 60),
                _ => (50, 60, 210),
            };
            // A little texture, which also keeps a row from repeating another.
            let t = (x.wrapping_add(frame * 8).wrapping_mul(31) ^ y.wrapping_mul(17)) as u8 & 7;
            out.extend_from_slice(&[b + t, g + t, r + t, 0xff]);
        }
    }
    out
}

/// A client drawing `moving_blocks` at about 60 fps on a thread of its own, as the app's side has
/// to keep reading meanwhile.
struct Drawer {
    drawing: Arc<std::sync::atomic::AtomicBool>,
    /// The frame last committed, once paused.
    last: Arc<std::sync::atomic::AtomicU32>,
    stop: Arc<std::sync::atomic::AtomicBool>,
    thread: Option<std::thread::JoinHandle<Pattern>>,
    /// Drawn in advance, as making one is slow enough in a test build to hold the client under
    /// the rate it's meant to draw at.
    frames: Arc<Vec<Vec<u8>>>,
}

impl Drawer {
    fn start(client: Pattern) -> Self {
        Self::start_at(client, Duration::from_millis(16))
    }

    fn start_at(mut client: Pattern, period: Duration) -> Self {
        use std::sync::atomic::AtomicBool;
        use std::sync::atomic::AtomicU32;
        use std::sync::atomic::Ordering;
        let frames: Vec<Vec<u8>> = (0..BLOCK_FRAMES).map(|f| moving_blocks(client.width, client.height, f)).collect();
        let frames = Arc::new(frames);
        let drawing = Arc::new(AtomicBool::new(true));
        let stop = Arc::new(AtomicBool::new(false));
        let last = Arc::new(AtomicU32::new(u32::MAX));
        let (d, s, l, pictures) = (drawing.clone(), stop.clone(), last.clone(), frames.clone());
        let thread = std::thread::spawn(move || {
            let mut frame = 0;
            while !s.load(Ordering::Acquire) {
                if d.load(Ordering::Acquire) {
                    let (w, h) = (client.width, client.height);
                    client.draw(&pictures[(frame % BLOCK_FRAMES) as usize], [0, 0, w, h], false);
                    frame += 1;
                    client.roundtrip();
                } else if frame > 0 {
                    // Silent: a request from it would make the compositor flush, as nothing else may.
                    l.store(frame - 1, Ordering::Release);
                }
                std::thread::sleep(period);
            }
            client
        });
        Self { drawing, last, stop, thread: Some(thread), frames }
    }

    /// Stops drawing, and returns the last frame's pixels once the compositor has them.
    fn pause(&self) -> Vec<u8> {
        use std::sync::atomic::Ordering;
        self.last.store(u32::MAX, Ordering::Release);
        self.drawing.store(false, Ordering::Release);
        let mut frame = u32::MAX;
        wait_for("the drawer to pause", || {
            frame = self.last.load(Ordering::Acquire);
            frame != u32::MAX
        });
        self.frames[(frame % BLOCK_FRAMES) as usize].clone()
    }

    fn resume(&self) {
        self.drawing.store(true, std::sync::atomic::Ordering::Release);
    }

    fn finish(mut self) -> Pattern {
        self.stop.store(true, std::sync::atomic::Ordering::Release);
        self.thread.take().unwrap().join().unwrap()
    }
}

impl Drop for Drawer {
    fn drop(&mut self) {
        self.stop.store(true, std::sync::atomic::Ordering::Release);
    }
}

/// Connects a drawing Xrgb8888 client of this size: its window's id, once the app has shown it.
fn draw_xrgb(compositor: &Compositor, app: &mut App, w: i32, h: i32) -> (u32, Drawer) {
    app.sync();
    let client = Pattern::connect_as(compositor, w, h, wl_shm::Format::Xrgb8888);
    let drawer = Drawer::start(client);
    let window = app.wait_json("toplevel")["id"].as_u64().unwrap() as u32;
    app.show(window, true);
    (window, drawer)
}

/// Reads until `surface` is in video, which its client's drawing must bring about.
fn until_in_video(app: &mut App, surface: u32) -> Commit {
    let c = app.wait_commit("the surface to go to video", |c| c.surface == surface && c.encoding == ENCODING_VIDEO);
    assert_ne!(c.flags & FLAG_FULL, 0, "its first VIDEO commit");
    c
}

/// The app's next commit on `surface` that carries a picture.
fn next_buffer(app: &mut App, surface: u32) -> Commit {
    app.wait_commit("a BUFFER commit", |c| c.surface == surface && c.flags & FLAG_BUFFER != 0)
}

/// Decodes units with ffmpeg, which must have nothing to say about them: each frame's RGBA.
fn decode(units: &[&[u8]], name: &str, width: u32, height: u32) -> Vec<Vec<u8>> {
    let dir = test_dir(&format!("decode-{name}"));
    let input = dir.join("in.h264");
    std::fs::write(&input, units.concat()).unwrap();
    let out = Command::new(std::env::var_os("FFMPEG").expect("FFMPEG comes with POCKETNIX_VIDEO_ENCODER"))
        .args(["-nostdin", "-v", "error", "-xerror", "-f", "h264", "-i"])
        .arg(&input)
        .args(["-fps_mode", "passthrough", "-f", "rawvideo", "-pix_fmt", "rgba", "-"])
        .env_remove("LD_LIBRARY_PATH")
        .output()
        .unwrap();
    assert!(out.status.success() && out.stderr.is_empty(), "ffmpeg: {}", String::from_utf8_lossy(&out.stderr));
    let _ = std::fs::remove_dir_all(dir);
    out.stdout.chunks_exact(width as usize * height as usize * 4).map(<[u8]>::to_vec).collect()
}

/// What ffprobe says of a stream's frames, in order: `(pict_type, key_frame)`, and its first's colour.
fn probe(units: &[&[u8]], name: &str) -> (Vec<(String, bool)>, Value) {
    let dir = test_dir(&format!("probe-{name}"));
    let input = dir.join("in.h264");
    std::fs::write(&input, units.concat()).unwrap();
    let out = Command::new(std::env::var_os("FFPROBE").expect("FFPROBE comes with POCKETNIX_VIDEO_ENCODER"))
        .args(["-v", "error", "-f", "h264", "-show_frames", "-of", "json"])
        .arg(&input)
        .env_remove("LD_LIBRARY_PATH")
        .output()
        .unwrap();
    assert!(out.status.success(), "ffprobe: {}", String::from_utf8_lossy(&out.stderr));
    let _ = std::fs::remove_dir_all(dir);
    let v: Value = serde_json::from_slice(&out.stdout).unwrap();
    let frames = v["frames"].as_array().unwrap();
    let list = frames.iter().map(|f| (f["pict_type"].as_str().unwrap().to_owned(), f["key_frame"] == 1)).collect();
    (list, frames[0].clone())
}

/// How far a decoded picture is from ARGB8888 rows `want`, over its top-left `w` × `h`: the mean of
/// each channel's distance. Stride is the decoded picture's width.
fn distance(decoded: &[u8], stride: i32, want: &[u8], w: i32, h: i32) -> f64 {
    let (mut sum, mut n) = (0u64, 0u64);
    for y in 0..h as usize {
        for x in 0..w as usize {
            let d = &decoded[(y * stride as usize + x) * 4..];
            let s = &want[(y * w as usize + x) * 4..];
            for (a, b) in [(d[0], s[2]), (d[1], s[1]), (d[2], s[0])] {
                sum += a.abs_diff(b) as u64;
                n += 1;
            }
        }
    }
    sum as f64 / n as f64
}

/// How many encoders the compositor is running right now.
fn encoders_running(compositor: &Compositor) -> usize {
    let pid = compositor.child.id();
    let tasks = std::fs::read_dir(format!("/proc/{pid}/task")).unwrap();
    tasks
        .filter_map(|task| std::fs::read_to_string(task.unwrap().path().join("children")).ok())
        .flat_map(|children| children.split_whitespace().map(str::to_owned).collect::<Vec<_>>())
        .filter(|child| std::fs::read(format!("/proc/{child}/cmdline")).is_ok_and(|c| c.windows(7).any(|w| w == b"encoder")))
        .count()
}

/// Every unit so far of a surface in video, from its last keyframe.
fn units_since_keyframe(app: &App, surface: u32) -> Vec<&[u8]> {
    let units = &app.in_video[&surface];
    let start = units.iter().rposition(|(full, _)| *full).expect("a keyframe");
    units[start..].iter().map(|(_, unit)| &unit[..]).collect()
}

/// A busy window goes to video, and its stream decodes to what was drawn, for an `w` × `h` buffer.
fn busy_window_decodes(name: &str, w: i32, h: i32) {
    let Some(encoder) = encoder_path() else { return };
    let compositor = video_compositor(name, &encoder);
    let mut app = App::connect_video(&compositor, 4);
    let (window, drawer) = draw_xrgb(&compositor, &mut app, w, h);

    let first = app.wait_commit("the first commit", |c| c.surface == window && c.flags & FLAG_BUFFER != 0);
    assert_ne!(first.encoding, ENCODING_VIDEO, "a surface isn't busy on its first commit");
    let entered = until_in_video(&mut app, window);
    assert_eq!((entered.width, entered.height), (w as u32, h as u32));
    for _ in 0..30 {
        let c = next_buffer(&mut app, window);
        assert_eq!(c.encoding, ENCODING_VIDEO, "a busy surface stays in video");
        assert_eq!(c.flags & FLAG_FULL, 0, "nothing asked for this keyframe");
    }

    let (cw, ch) = ((w + 1) / 2 * 2, (h + 1) / 2 * 2);
    let units = units_since_keyframe(&app, window);
    let sps = h264::check_unit(units[0], true, w as u32, h as u32).unwrap().unwrap();
    assert_eq!(sps.colour, Some((false, 6, 6, 6)), "limited range, smpte170m");
    let frames = decode(&units, name, cw as u32, ch as u32);
    assert_eq!(frames.len(), units.len(), "a frame per unit");
    let (types, colour) = probe(&units, name);
    assert_eq!(colour["color_range"], "tv");
    assert_eq!(colour["color_space"], "smpte170m");
    assert!(types[0].1 && types[1..].iter().all(|(t, key)| t == "P" && !key), "{types:?}");

    // A keyframe alone, of a picture known exactly, on request and with the client idle.
    let want = drawer.pause();
    app.send_json(json!({"type": "video-keyframe", "surface": window}));
    let key = app.wait_commit("the answer to video-keyframe", |c| c.surface == window && c.flags & FLAG_FULL != 0);
    assert_eq!(key.encoding, ENCODING_VIDEO, "not idle for long enough to leave");
    let unit = app.in_video[&window].last().unwrap().1.clone();
    let frames = decode(&[&unit], &format!("{name}-key"), cw as u32, ch as u32);
    assert_eq!(frames.len(), 1);
    let off = distance(&frames[0], cw, &want, w, h);
    assert!(off < 12.0, "the keyframe is {off} away from what was drawn");

    // An odd side's padding repeats the picture's edge, which the app crops away.
    if w != cw {
        let off = (0..h as usize).map(|y| {
            let row = &frames[0][y * cw as usize * 4..];
            (0..3).map(|c| row[(w as usize - 1) * 4 + c].abs_diff(row[w as usize * 4 + c]) as u64).sum::<u64>()
        });
        let mean = off.sum::<u64>() as f64 / h as f64 / 3.0;
        assert!(mean < 12.0, "the padded column is {mean} from its neighbour");
    }

    // A reconnect starts over: its replay is whole, and video comes back with a new keyframe.
    drawer.resume();
    let mut second = App::connect_video(&compositor, 4);
    second.show(window, true);
    let replay = second.wait_commit("the replay", |c| c.surface == window);
    assert_ne!(replay.flags & FLAG_FULL, 0, "a replay is FULL");
    let again = until_in_video(&mut second, window);
    let unit = second.in_video[&window][0].1.clone();
    assert_eq!(again.flags & FLAG_FULL, FLAG_FULL);
    assert_eq!(decode(&[&unit], &format!("{name}-again"), cw as u32, ch as u32).len(), 1);
    // The connection it replaced encodes nothing more: one stream, one encoder.
    drop(app);
    wait_for("the old connection's encoder to end", || {
        let _ = second.next();
        encoders_running(&compositor) == 1
    });
    drop(drawer.finish());
}

#[test]
fn per_window_video_a_busy_window_decodes() {
    busy_window_decodes("video-even", 640, 360);
}

#[test]
fn per_window_video_an_odd_size_is_padded_and_cropped() {
    busy_window_decodes("video-odd", 641, 361);
}

#[test]
fn per_window_video_needs_the_hello_to_offer_it() {
    let Some(encoder) = encoder_path() else { return };
    let compositor = video_compositor("video-unoffered", &encoder);
    let hellos = [
        json!({}),
        json!({"videoCodecs": ["h264"]}),
        json!({"videoCodecs": ["h264"], "videoSurfaces": 0}),
        json!({"videoCodecs": ["av1"], "videoSurfaces": 4}),
        json!({"videoCodecs": ["h264"], "videoSurfaces": 4, "hashes": true}),
    ];
    let (mut first, drawer) = {
        let mut app = App::connect_with_hello(&compositor, hellos[0].clone());
        let (window, drawer) = draw_xrgb(&compositor, &mut app, 640, 360);
        ((app, window), drawer)
    };
    let window = first.1;
    let mut commits = 0;
    let deadline = Instant::now() + Duration::from_secs(2);
    while Instant::now() < deadline {
        commits += u32::from(next_buffer(&mut first.0, window).encoding != ENCODING_VIDEO);
    }
    assert!(commits > 30, "only {commits} commits to judge by");
    for hello in &hellos[1..] {
        let mut app = App::connect_with_hello(&compositor, hello.clone());
        app.show(window, true);
        // App::commit panics on a VIDEO commit this hello didn't offer; `hashes` on one with a hash.
        let deadline = Instant::now() + Duration::from_secs(2);
        while Instant::now() < deadline {
            let c = next_buffer(&mut app, window);
            assert_ne!(c.encoding, ENCODING_VIDEO, "VIDEO after {hello}");
        }
    }
    drop(drawer.finish());
}

#[test]
fn per_window_video_without_an_encoder_stays_in_pixels() {
    if encoder_path().is_none() {
        return;
    }
    let compositor = Compositor::start("video-no-encoder");
    let mut app = App::connect_video(&compositor, 4);
    let (window, drawer) = draw_xrgb(&compositor, &mut app, 640, 360);
    let deadline = Instant::now() + Duration::from_secs(2);
    while Instant::now() < deadline {
        assert_ne!(next_buffer(&mut app, window).encoding, ENCODING_VIDEO);
    }
    drop(drawer.finish());
}

#[test]
fn per_window_video_pixels_falls_back_until_resumed() {
    let Some(encoder) = encoder_path() else { return };
    let compositor = video_compositor("video-fallback", &encoder);
    let mut app = App::connect_video(&compositor, 4);
    let (window, drawer) = draw_xrgb(&compositor, &mut app, 640, 360);
    until_in_video(&mut app, window);

    app.send_json(json!({"type": "video-pixels", "surface": window}));
    let pixels = app.wait_commit("FULL pixels", |c| c.surface == window && c.encoding != ENCODING_VIDEO && c.flags & FLAG_BUFFER != 0);
    assert_ne!(pixels.flags & FLAG_FULL, 0, "the first pixel commit after VIDEO");
    let deadline = Instant::now() + Duration::from_secs(2);
    while Instant::now() < deadline {
        assert_ne!(next_buffer(&mut app, window).encoding, ENCODING_VIDEO, "VIDEO after video-pixels");
    }

    // It outlives the surface's leaving the window and coming back: the window unmaps and remaps.
    let mut client = drawer.finish();
    client.surface.attach(None, 0, 0);
    client.surface.commit();
    client.roundtrip();
    app.wait_json_where("toplevel-removed", |v| v["id"] == window);
    let (w, h) = (client.width, client.height);
    client.surface.commit();
    client.dispatch_until("the configure of a remap", |s| s.configure.is_some());
    client.draw(&moving_blocks(w, h, 0), [0, 0, w, h], false);
    app.wait_json_where("toplevel", |v| v["id"] == window);
    app.show(window, true);
    let drawer = Drawer::start(client);
    let deadline = Instant::now() + Duration::from_secs(2);
    while Instant::now() < deadline {
        assert_ne!(next_buffer(&mut app, window).encoding, ENCODING_VIDEO, "VIDEO after a remap, with video-pixels in force");
    }

    app.send_json(json!({"type": "video-resume", "surface": window}));
    until_in_video(&mut app, window);
    drop(drawer.finish());
}

#[test]
fn per_window_video_a_window_hidden_gets_pixels_with_its_client_idle() {
    let Some(encoder) = encoder_path() else { return };
    let compositor = video_compositor("video-hidden", &encoder);
    let mut app = App::connect_video(&compositor, 4);
    let (window, drawer) = draw_xrgb(&compositor, &mut app, 640, 360);
    until_in_video(&mut app, window);

    // Straight away, not when idleness would have taken it out anyway. A stalled machine can
    // miss that once, so it has a few tries.
    let mut left_at_once = false;
    for _ in 0..3 {
        let want = drawer.pause();
        let paused = Instant::now();
        app.show(window, false);
        let pixels = app.wait_commit("FULL pixels", |c| c.surface == window && c.encoding != ENCODING_VIDEO && c.flags & FLAG_BUFFER != 0);
        left_at_once = paused.elapsed() < Duration::from_millis(900);
        assert_ne!(pixels.flags & FLAG_FULL, 0, "a hidden window's reference copy");
        assert!(!app.in_video.contains_key(&window));
        let got = &app.layers[&window].pixels;
        assert!(got.chunks(4).zip(want.chunks(4)).all(|(g, w)| g[..3] == [w[2], w[1], w[0]]), "exactly what was drawn");

        // Visible again, video comes back once its client is drawing.
        app.show(window, true);
        drawer.resume();
        until_in_video(&mut app, window);
        if left_at_once {
            break;
        }
    }
    assert!(left_at_once, "the window's surface left video no sooner than an idle one does");

    // Hidden with its client still drawing, it stays out of video until it's shown again.
    app.show(window, false);
    app.wait_commit("FULL pixels", |c| c.surface == window && c.encoding != ENCODING_VIDEO && c.flags & FLAG_FULL != 0);
    let deadline = Instant::now() + Duration::from_secs(2);
    while Instant::now() < deadline {
        assert_ne!(next_buffer(&mut app, window).encoding, ENCODING_VIDEO, "VIDEO to a hidden window");
    }
    app.show(window, true);
    until_in_video(&mut app, window);
    drop(drawer.finish());
}

#[test]
fn per_window_video_an_idle_surface_leaves_and_frees_its_slot() {
    let Some(encoder) = encoder_path() else { return };
    let compositor = video_compositor("video-idle", &encoder);
    // One slot: App::commit panics if a second surface enters before the first has left.
    let mut app = App::connect_video(&compositor, 1);
    let (first, first_drawer) = draw_xrgb(&compositor, &mut app, 640, 360);
    until_in_video(&mut app, first);

    let (second, second_drawer) = draw_xrgb(&compositor, &mut app, 640, 360);
    let deadline = Instant::now() + Duration::from_secs(2);
    while Instant::now() < deadline {
        let c = next_buffer(&mut app, second);
        assert_ne!(c.encoding, ENCODING_VIDEO, "a second surface in video with a limit of 1");
    }

    let want = first_drawer.pause();
    let left = app.wait_commit("the idle surface's pixels", |c| c.surface == first && c.encoding != ENCODING_VIDEO && c.flags & FLAG_BUFFER != 0);
    assert_ne!(left.flags & FLAG_FULL, 0, "leaving video");
    let got = &app.layers[&first].pixels;
    assert!(got.chunks(4).zip(want.chunks(4)).all(|(g, w)| g[..3] == [w[2], w[1], w[0]]), "exactly what was drawn");
    until_in_video(&mut app, second);
    drop(first_drawer.finish());
    drop(second_drawer.finish());
}

#[test]
fn per_window_video_an_idle_surface_leaves_with_nothing_else_going_on() {
    let Some(encoder) = encoder_path() else { return };
    let dir = test_dir("video-idle-alone-data");
    // Nothing to watch in the data dirs: a change there would wake the compositor too.
    let compositor = Compositor::start_with("video-idle-alone", |cmd| {
        cmd.arg("--video-encoder").arg(&encoder).env("XDG_DATA_HOME", &dir).env("XDG_DATA_DIRS", &dir);
    });
    let mut app = App::connect_video(&compositor, 4);
    let (window, drawer) = draw_xrgb(&compositor, &mut app, 640, 360);
    until_in_video(&mut app, window);
    // Past this its client is silent and the app has nothing to say: only the compositor can act,
    // which it does long before anything else in it happens to wake it.
    let want = drawer.pause();
    let paused = Instant::now();
    let left = app.wait_commit("the idle surface's pixels", |c| c.surface == window && c.encoding != ENCODING_VIDEO && c.flags & FLAG_BUFFER != 0);
    assert_ne!(left.flags & FLAG_FULL, 0, "leaving video");
    assert!(paused.elapsed() < Duration::from_secs(8), "it took {:?} to leave", paused.elapsed());
    let got = &app.layers[&window].pixels;
    assert!(got.chunks(4).zip(want.chunks(4)).all(|(g, w)| g[..3] == [w[2], w[1], w[0]]), "exactly what was drawn");
    wait_for("its encoder to end", || encoders_running(&compositor) == 0);
    drop(drawer.finish());
    let _ = std::fs::remove_dir_all(dir);
}

#[test]
fn per_window_video_alpha_stays_in_pixels_unless_an_opaque_region_covers_it() {
    let Some(encoder) = encoder_path() else { return };
    let compositor = video_compositor("video-alpha", &encoder);
    let mut app = App::connect_video(&compositor, 4);
    app.sync();
    let (w, h) = (640, 360);
    let drawer = Drawer::start(Pattern::connect(&compositor, w, h));
    let window = app.wait_json("toplevel")["id"].as_u64().unwrap() as u32;
    app.show(window, true);
    let deadline = Instant::now() + Duration::from_secs(2);
    while Instant::now() < deadline {
        assert_ne!(next_buffer(&mut app, window).encoding, ENCODING_VIDEO, "ARGB without an opaque region");
    }

    let client = drawer.finish();
    let region = client.compositor.create_region(&client.qh, ());
    region.add(0, 0, w, h);
    client.surface.set_opaque_region(Some(&region));
    client.surface.commit();
    let drawer = Drawer::start(client);
    let c = until_in_video(&mut app, window);
    assert_eq!(c.format, 2);

    // Its region shrinking is a format change, and it goes back to pixels with alpha.
    let client = drawer.finish();
    client.surface.set_opaque_region(None);
    client.surface.commit();
    let drawer = Drawer::start(client);
    let c = app.wait_commit("pixels again", |c| c.surface == window && c.encoding != ENCODING_VIDEO && c.flags & FLAG_BUFFER != 0);
    assert_eq!((c.flags & FLAG_FULL, c.format), (FLAG_FULL, 1));
    drop(drawer.finish());
}

#[test]
fn per_window_video_an_odd_transformed_surface_stays_in_pixels() {
    let Some(encoder) = encoder_path() else { return };
    let compositor = video_compositor("video-transform", &encoder);
    let mut app = App::connect_video(&compositor, 4);
    app.sync();
    let client = Pattern::connect_as(&compositor, 641, 360, wl_shm::Format::Xrgb8888);
    client.surface.set_buffer_transform(wl_output::Transform::_90);
    let drawer = Drawer::start(client);
    let window = app.wait_json("toplevel")["id"].as_u64().unwrap() as u32;
    app.show(window, true);
    let deadline = Instant::now() + Duration::from_secs(2);
    while Instant::now() < deadline {
        assert_ne!(next_buffer(&mut app, window).encoding, ENCODING_VIDEO, "an odd side and a transform");
    }
    drop(drawer.finish());

    // An even one may: the picture takes the buffer's place, transform and all.
    let client = Pattern::connect_as(&compositor, 640, 360, wl_shm::Format::Xrgb8888);
    client.surface.set_buffer_transform(wl_output::Transform::_90);
    let drawer = Drawer::start(client);
    let even = app.wait_json_where("toplevel", |v| v["id"] != window)["id"].as_u64().unwrap() as u32;
    app.show(even, true);
    let c = until_in_video(&mut app, even);
    assert_eq!(c.transform, 1);
    drop(drawer.finish());
}

#[test]
fn per_window_video_a_removed_surface_has_no_commits_after_its_removal() {
    let Some(encoder) = encoder_path() else { return };
    let compositor = video_compositor("video-removed", &encoder);
    let mut app = App::connect_video(&compositor, 4);
    let (window, drawer) = draw_xrgb(&compositor, &mut app, 640, 360);
    until_in_video(&mut app, window);
    let client = drawer.finish();
    // A last picture on its way to the encoder as the window goes.
    let (w, h) = (client.width, client.height);
    let mut client = client;
    client.draw(&moving_blocks(w, h, 1), [0, 0, w, h], false);
    client.roundtrip();
    client.toplevel.destroy();
    client.surface.destroy();
    client.roundtrip();
    app.wait_json_where("toplevel-removed", |v| v["id"] == window);
    // App::commit panics on a commit for it from here on, and the encoder's still at it.
    app.sync();
    std::thread::sleep(Duration::from_millis(100));
    app.sync();
}

/// A compositor whose encoder is a shell script of `body`.
fn broken_encoder_compositor(name: &str, body: &str) -> (Compositor, PathBuf) {
    let dir = test_dir(&format!("{name}-encoder"));
    let script = dir.join("encoder");
    write(&script, format!("#!/bin/sh\n{body}\n"));
    std::fs::set_permissions(&script, std::fs::Permissions::from_mode(0o755)).unwrap();
    (video_compositor(name, &script), dir)
}

/// Whatever became of the encoder, the window goes on in pixels with nothing lost, for good.
fn survives_a_broken_encoder(name: &str, body: &str) {
    if encoder_path().is_none() {
        return;
    }
    let (compositor, dir) = broken_encoder_compositor(name, body);
    let mut app = App::connect_video(&compositor, 4);
    let (window, drawer) = draw_xrgb(&compositor, &mut app, 640, 360);
    // Each commit that went to it comes as FULL pixels instead, in its place. App::commit would
    // refuse a non-FULL one, or a seq out of order, and the first the app saw decides nothing.
    let mut full_pixels = 0;
    let mut seq = 0;
    let deadline = Instant::now() + Duration::from_secs(6);
    while Instant::now() < deadline {
        let c = next_buffer(&mut app, window);
        assert_ne!(c.encoding, ENCODING_VIDEO, "VIDEO from a broken encoder");
        assert!(c.seq > seq);
        seq = c.seq;
        full_pixels += u32::from(c.flags & FLAG_FULL != 0);
    }
    assert!(full_pixels >= 2, "the first commit and the one the encoder failed");
    let want = drawer.pause();
    app.sync();
    std::thread::sleep(Duration::from_millis(200));
    app.sync();
    let got = &app.layers[&window].pixels;
    assert!(got.chunks(4).zip(want.chunks(4)).all(|(g, w)| g[..3] == [w[2], w[1], w[0]]), "exactly what was drawn");
    drop(drawer.finish());
    let _ = std::fs::remove_dir_all(dir);
}

#[test]
fn per_window_video_an_encoder_that_dies_leaves_pixels() {
    survives_a_broken_encoder("video-dead-encoder", "exit 1");
}

#[test]
fn per_window_video_an_encoder_that_hangs_leaves_pixels() {
    survives_a_broken_encoder("video-hung-encoder", "exec sleep 1000");
}

#[test]
fn per_window_video_an_encoder_dying_mid_stream_leaves_full_pixels() {
    let Some(encoder) = encoder_path() else { return };
    let body = format!("(sleep 2; kill -9 $$) &\nexec '{}' \"$@\"", encoder.display());
    let (compositor, dir) = broken_encoder_compositor("video-dying-encoder", &body);
    let mut app = App::connect_video(&compositor, 4);
    let (window, drawer) = draw_xrgb(&compositor, &mut app, 640, 360);
    until_in_video(&mut app, window);
    // App::commit refuses a non-FULL pixel commit after VIDEO: one on its way to the encoder when
    // it died has to become FULL.
    let c = app.wait_commit("pixels", |c| c.surface == window && c.encoding != ENCODING_VIDEO && c.flags & FLAG_BUFFER != 0);
    assert_ne!(c.flags & FLAG_FULL, 0);
    let deadline = Instant::now() + Duration::from_secs(2);
    while Instant::now() < deadline {
        assert_ne!(next_buffer(&mut app, window).encoding, ENCODING_VIDEO, "VIDEO after its encoder failed");
    }
    drop(drawer.finish());
    let _ = std::fs::remove_dir_all(dir);
}

#[test]
fn per_window_video_a_missing_encoder_leaves_pixels() {
    if encoder_path().is_none() {
        return;
    }
    let compositor = video_compositor("video-no-program", Path::new("/nonexistent/encoder"));
    let mut app = App::connect_video(&compositor, 4);
    let (window, drawer) = draw_xrgb(&compositor, &mut app, 640, 360);
    let deadline = Instant::now() + Duration::from_secs(3);
    while Instant::now() < deadline {
        assert_ne!(next_buffer(&mut app, window).encoding, ENCODING_VIDEO);
    }
    drop(drawer.finish());
}
