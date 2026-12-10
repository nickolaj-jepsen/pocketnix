//! The desktop's Wayland connection: capture, output changes, the virtual input devices and the input
//! method, on the main loop's thread.

use anyhow::{Context, Result, anyhow};
use serde_json::{Value, json};
use std::collections::{BTreeSet, VecDeque};
use std::os::fd::{AsFd, AsRawFd, FromRawFd, OwnedFd};
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{Duration, Instant};
use wayland_client::backend::WaylandError;
use wayland_client::globals::{BindError, GlobalList, GlobalListContents};
use wayland_client::protocol::wl_keyboard::KeyState;
use wayland_client::protocol::wl_pointer::{Axis, AxisSource, ButtonState};
use wayland_client::protocol::wl_shm::{Format, WlShm};
use wayland_client::protocol::{wl_buffer, wl_callback, wl_output, wl_registry, wl_seat, wl_shm_pool};
use wayland_client::{Connection, Dispatch, Proxy, QueueHandle, WEnum, event_created_child};
use wayland_protocols::ext::image_capture_source::v1::client::ext_image_capture_source_v1::ExtImageCaptureSourceV1;
use wayland_protocols::ext::image_capture_source::v1::client::ext_output_image_capture_source_manager_v1::ExtOutputImageCaptureSourceManagerV1;
use wayland_protocols::ext::image_copy_capture::v1::client::ext_image_copy_capture_frame_v1::{
    self, ExtImageCopyCaptureFrameV1, FailureReason,
};
use wayland_protocols::ext::image_copy_capture::v1::client::ext_image_copy_capture_manager_v1::{
    ExtImageCopyCaptureManagerV1, Options as CaptureOptions,
};
use wayland_protocols::ext::image_copy_capture::v1::client::ext_image_copy_capture_session_v1::{
    self, ExtImageCopyCaptureSessionV1,
};
use wayland_protocols_misc::zwp_input_method_v2::client::zwp_input_method_manager_v2::ZwpInputMethodManagerV2;
use wayland_protocols_misc::zwp_input_method_v2::client::zwp_input_method_v2::{self, ZwpInputMethodV2};
use wayland_protocols_misc::zwp_virtual_keyboard_v1::client::zwp_virtual_keyboard_manager_v1::ZwpVirtualKeyboardManagerV1;
use wayland_protocols_misc::zwp_virtual_keyboard_v1::client::zwp_virtual_keyboard_v1::ZwpVirtualKeyboardV1;
use wayland_protocols_wlr::output_management::v1::client::zwlr_output_configuration_head_v1::ZwlrOutputConfigurationHeadV1;
use wayland_protocols_wlr::output_management::v1::client::zwlr_output_configuration_v1::{
    self, ZwlrOutputConfigurationV1,
};
use wayland_protocols_wlr::output_management::v1::client::zwlr_output_head_v1::{self, ZwlrOutputHeadV1};
use wayland_protocols_wlr::output_management::v1::client::zwlr_output_manager_v1::{self, ZwlrOutputManagerV1};
use wayland_protocols_wlr::output_management::v1::client::zwlr_output_mode_v1::ZwlrOutputModeV1;
use wayland_protocols_wlr::virtual_pointer::v1::client::zwlr_virtual_pointer_manager_v1::ZwlrVirtualPointerManagerV1;
use wayland_protocols_wlr::virtual_pointer::v1::client::zwlr_virtual_pointer_v1::ZwlrVirtualPointerV1;

use crate::bridge::Bridge;
use crate::desktop;
use crate::encoder::PixelOrder;
use crate::keyboard::Keyboard;
use crate::proto::{self, Ime, Input};
use crate::stream::{Captured, Item, Mapping, Stream};

/// A failed capture is tried again after this, not at once in a loop.
const RETRY: Duration = Duration::from_millis(100);
/// One capture being filled, one being converted.
const BUFFERS: usize = 2;
/// The output's refresh in mHz: the ceiling on frames, and what x264's VBV assumes.
const REFRESH_MHZ: i32 = 60_000;
/// One wheel notch in `wl_pointer.axis` units, as libinput reports it.
const AXIS_PER_STEP: f64 = 15.0;
const V120_PER_STEP: i32 = 120;

/// text-input-v3's content purposes and hints, as the `text-input` message names them.
const PURPOSES: [&str; 14] = [
    "normal", "alpha", "digits", "number", "phone", "url", "email", "name", "password", "pin", "date", "time",
    "datetime", "terminal",
];
const HINTS: [&str; 10] = [
    "completion",
    "spellcheck",
    "auto-capitalization",
    "lowercase",
    "uppercase",
    "titlecase",
    "hidden-text",
    "sensitive-data",
    "latin",
    "multiline",
];

/// A capture buffer: its bytes belong to the compositor while a frame is out, and to the writer
/// while `busy`.
struct Buffer {
    wl: wl_buffer::WlBuffer,
    pixels: Arc<Mapping>,
    busy: Arc<AtomicBool>,
}

/// The capture session's constraints as they arrive, up to its `done`.
#[derive(Default)]
struct Constraints {
    size: Option<(u32, u32)>,
    format: Option<(Format, PixelOrder)>,
}

/// The input method's double-buffered state, applied by its `done`.
#[derive(Clone, Default)]
struct ImFields {
    active: bool,
    surrounding: Option<(String, u32, u32)>,
    cause_input_method: bool,
    hint: u32,
    purpose: u32,
}

/// `text-input`'s side of the input method.
#[derive(Default)]
struct InputMethod {
    pending: ImFields,
    /// An `activate` since the last `done`.
    activated: bool,
    current: ImFields,
    /// `done`s so far, which `commit` must echo: wlroots drops a commit with any other serial.
    dones: u32,
    /// `ime`s not known to have landed; the first is out when `checking`.
    queue: VecDeque<Ime>,
    /// A sync follows the first's commit: a `done` before its answer crossed the commit, which
    /// then went nowhere.
    checking: bool,
    crossed: bool,
    session: u32,
    sessions: u32,
    /// The last `ime` serial applied by a commit, and that serial when the client last committed.
    sent_serial: u32,
    applied: u32,
    /// The last `text-input` the stream got.
    sent: Option<Value>,
}

/// The connection to a running desktop and what lives as long as it.
pub struct Desktop {
    conn: Connection,
    qh: QueueHandle<Bridge>,
    running: desktop::Running,
    shm: WlShm,
    output: wl_output::WlOutput,
    source_manager: ExtOutputImageCaptureSourceManagerV1,
    capture_manager: ExtImageCopyCaptureManagerV1,
    output_manager: ZwlrOutputManagerV1,
    head: Option<ZwlrOutputHeadV1>,
    /// The output manager's last `done`, which a configuration must name.
    config_serial: u32,
    pointer: ZwlrVirtualPointerV1,
    keyboard_device: ZwpVirtualKeyboardV1,
    keyboard: Keyboard,
    input_method: ZwpInputMethodV2,
    im: InputMethod,
    /// What the output was last set to.
    size: Option<(u32, u32, f64)>,
    /// Sent to the output manager, with no answer yet.
    applying: Option<(u32, u32, f64)>,
    /// What to apply after that, or once the manager's `done` allows it.
    next_apply: Option<(u32, u32, f64)>,
    capture: Option<Capture>,
    /// Counts capture sessions, so a late event of an old one isn't taken for the current one's.
    session_id: u64,
    buffers: Vec<Buffer>,
    buffer_format: Option<(u32, u32, Format)>,
    held_keys: BTreeSet<u32>,
    held_buttons: BTreeSet<u32>,
    /// What v120 hasn't yet made a whole step, by axis.
    v120_rest: (i32, i32),
    /// The stream's last position: POINTER_MOTION is sent only when it changes.
    position: Option<(u32, u32)>,
    /// Whether the touch helper is connected, which the answer to a Hello says.
    pub(crate) touch: bool,
}

/// A capture session and its one frame in flight.
struct Capture {
    id: u64,
    source: ExtImageCaptureSourceV1,
    session: ExtImageCopyCaptureSessionV1,
    constraints: Constraints,
    ready: Option<Ready>,
    frame: Option<ExtImageCopyCaptureFrameV1>,
    frame_buffer: usize,
    frame_time: Option<u64>,
    /// No frame finished yet, so the next `capture` comes whether or not anything changed.
    fresh: bool,
    retry_at: Option<Instant>,
}

#[derive(Clone, Copy)]
struct Ready {
    width: u32,
    height: u32,
    format: Format,
    order: PixelOrder,
}

impl Drop for Capture {
    fn drop(&mut self) {
        if let Some(frame) = self.frame.take() {
            frame.destroy();
        }
        self.session.destroy();
        self.source.destroy();
    }
}

/// A monotonic time.
fn monotonic() -> libc::timespec {
    let mut t = libc::timespec { tv_sec: 0, tv_nsec: 0 };
    // SAFETY: t is a live timespec, and this clock always exists.
    unsafe { libc::clock_gettime(libc::CLOCK_MONOTONIC, &mut t) };
    t
}

fn now_us() -> u64 {
    let t = monotonic();
    t.tv_sec as u64 * 1_000_000 + t.tv_nsec as u64 / 1000
}

/// The millisecond clock Wayland's input events go by, which wraps.
fn now_ms() -> u32 {
    (now_us() / 1000) as u32
}

impl Desktop {
    /// A new stream's start: what the last one knew of this is gone.
    pub(crate) fn begin_stream(&mut self) {
        self.im.sessions = 0;
        self.im.sent = None;
        self.im.queue.clear();
        self.position = None;
    }

    /// No stream needs pictures: the session goes, and with it the compositor's work for it.
    pub(crate) fn stop_capture(&mut self) {
        self.capture = None;
    }

    pub(crate) fn flush(&self) -> Result<(), WaylandError> {
        self.conn.flush()
    }

    /// How long until a failed capture is tried again.
    pub(crate) fn retry_in(&self) -> Option<Duration> {
        self.capture.as_ref()?.retry_at.map(|at| at.saturating_duration_since(Instant::now()))
    }

    pub(crate) fn set_layout(&mut self, layout: String, variant: String) {
        self.keyboard.set_layout(&self.keyboard_device, layout, variant);
    }

    pub(crate) fn type_text(&mut self, text: &str) {
        self.keyboard.type_text(&self.keyboard_device, now_ms(), text);
    }
}

impl Desktop {
    pub(crate) fn new(
        conn: Connection,
        qh: QueueHandle<Bridge>,
        running: desktop::Running,
        globals: &GlobalList,
    ) -> Result<Self> {
        fn need(what: &'static str) -> impl Fn(BindError) -> anyhow::Error {
            move |e| anyhow!("the desktop offers no {what}: {e}")
        }
        let seat: wl_seat::WlSeat = globals.bind(&qh, 1..=9, ()).map_err(need("wl_seat"))?;
        let shm: WlShm = globals.bind(&qh, 1..=1, ()).map_err(need("wl_shm"))?;
        let output: wl_output::WlOutput = globals.bind(&qh, 1..=4, ()).map_err(need("wl_output"))?;
        let source_manager: ExtOutputImageCaptureSourceManagerV1 =
            globals.bind(&qh, 1..=1, ()).map_err(need("capture source"))?;
        let capture_manager: ExtImageCopyCaptureManagerV1 =
            globals.bind(&qh, 1..=1, ()).map_err(need("image capture"))?;
        let output_manager: ZwlrOutputManagerV1 = globals.bind(&qh, 1..=4, ()).map_err(need("output management"))?;
        let pointers: ZwlrVirtualPointerManagerV1 = globals.bind(&qh, 1..=2, ()).map_err(need("virtual pointer"))?;
        let keyboards: ZwpVirtualKeyboardManagerV1 = globals.bind(&qh, 1..=1, ()).map_err(need("virtual keyboard"))?;
        let methods: ZwpInputMethodManagerV2 = globals.bind(&qh, 1..=1, ()).map_err(need("input method"))?;

        // Once, and for the session: the last device leaving takes the seat's capability and
        // focus with it.
        let pointer = pointers.create_virtual_pointer(Some(&seat), &qh, ());
        let keyboard_device = keyboards.create_virtual_keyboard(&seat, &qh, ());
        let keyboard = Keyboard::new()?;
        keyboard.install(&keyboard_device)?;
        let input_method = methods.get_input_method(&seat, &qh, ());
        Ok(Self {
            conn,
            qh,
            running,
            shm,
            output,
            source_manager,
            capture_manager,
            output_manager,
            head: None,
            config_serial: 0,
            pointer,
            keyboard_device,
            keyboard,
            input_method,
            im: InputMethod::default(),
            size: None,
            applying: None,
            next_apply: None,
            capture: None,
            session_id: 0,
            buffers: Vec::new(),
            buffer_format: None,
            held_keys: BTreeSet::new(),
            held_buttons: BTreeSet::new(),
            v120_rest: (0, 0),
            touch: false,
            position: None,
        })
    }

    /// Asks for this size and scale. The answer waits for a new capture session's constraints.
    pub(crate) fn request_output(&mut self, width: u32, height: u32, scale: f64) {
        let want = (width, height, scale);
        if self.applying.is_some() {
            self.next_apply = Some(want);
        } else if self.size == Some(want) {
            self.new_capture();
        } else {
            self.apply(want);
        }
    }

    fn apply(&mut self, want: (u32, u32, f64)) {
        let Some(head) = self.head.clone() else {
            self.next_apply = Some(want);
            return;
        };
        let (width, height, scale) = want;
        let config = self.output_manager.create_configuration(self.config_serial, &self.qh, ());
        let config_head = config.enable_head(&head, &self.qh, ());
        config_head.set_custom_mode(width as i32, height as i32, REFRESH_MHZ);
        config_head.set_scale(scale);
        config.apply();
        self.applying = Some(want);
        self.capture = None;
    }

    /// A new session: its first frame comes whether or not anything changed.
    fn new_capture(&mut self) {
        self.capture = None;
        self.session_id += 1;
        let source = self.source_manager.create_source(&self.output, &self.qh, ());
        let session =
            self.capture_manager.create_session(&source, CaptureOptions::PaintCursors, &self.qh, self.session_id);
        self.capture = Some(Capture {
            id: self.session_id,
            source,
            session,
            constraints: Constraints::default(),
            ready: None,
            frame: None,
            frame_buffer: 0,
            frame_time: None,
            fresh: true,
            retry_at: None,
        });
    }

    /// KEYFRAME: a unit comes whether or not anything changed, so unless a new session already
    /// promises one, this makes one.
    pub(crate) fn renew_fresh_capture(&mut self) {
        if self.applying.is_none() && !self.capture.as_ref().is_some_and(|c| c.fresh) {
            self.new_capture();
        }
    }

    /// Acts on constraints a session's `done` has settled.
    pub(crate) fn settle_capture(&mut self, stream: &mut Stream) {
        if self.applying.is_some() || self.next_apply.is_some() {
            return;
        }
        if self.capture.is_none() {
            self.new_capture();
            return;
        }
        let capture = self.capture.as_ref().expect("just looked");
        if let Some(at) = capture.retry_at
            && Instant::now() >= at
        {
            self.new_capture();
            return;
        }
        let Some(ready) = capture.ready else { return };
        if self.buffer_format != Some((ready.width, ready.height, ready.format))
            && let Err(e) = self.make_buffers(ready)
        {
            eprintln!("capture buffers: {e:#}");
            return;
        }
        let scale = self.size.map_or(1.0, |s| s.2);
        // The desktop's own config may set an odd mode; a stream's size is even.
        let (width, height) = (ready.width & !1, ready.height & !1);
        let now = (width, height, scale);
        // Whatever set it: the next request for this size has nothing to apply, or a change to make.
        self.size = Some((ready.width, ready.height, scale));
        if let Some((version, _)) = stream.unanswered_hello.take() {
            stream.announced = now;
            stream.send(proto::answer_line(version, width, height, scale, &self.running.instance, self.touch));
            self.publish_text_input(stream, true);
        } else if stream.output_pending || stream.announced != now {
            stream.announced = now;
            stream.output_pending = false;
            stream.send_output(proto::json_frame(
                &json!({"type": "output", "width": width, "height": height, "scale": scale}),
            ));
        }
    }

    fn make_buffers(&mut self, ready: Ready) -> Result<()> {
        for b in self.buffers.drain(..) {
            b.wl.destroy();
        }
        self.buffer_format = None;
        let stride = ready.width * 4;
        let size = stride as usize * ready.height as usize;
        for _ in 0..BUFFERS {
            // SAFETY: the name is NUL-terminated, and the result is checked.
            let fd = unsafe { libc::memfd_create(c"pocketnix-capture".as_ptr(), libc::MFD_CLOEXEC) };
            if fd < 0 {
                return Err(std::io::Error::last_os_error()).context("memfd_create");
            }
            // SAFETY: just created, and owned from here.
            let fd = unsafe { OwnedFd::from_raw_fd(fd) };
            // SAFETY: integers, on the descriptor above.
            if unsafe { libc::ftruncate(fd.as_raw_fd(), size as libc::off_t) } != 0 {
                return Err(std::io::Error::last_os_error()).context("sizing a capture buffer");
            }
            // SAFETY: a new shared mapping of the descriptor's whole size, checked below.
            let ptr = unsafe {
                libc::mmap(
                    std::ptr::null_mut(),
                    size,
                    libc::PROT_READ | libc::PROT_WRITE,
                    libc::MAP_SHARED,
                    fd.as_raw_fd(),
                    0,
                )
            };
            if ptr == libc::MAP_FAILED {
                return Err(std::io::Error::last_os_error()).context("mapping a capture buffer");
            }
            let pool = self.shm.create_pool(fd.as_fd(), size as i32, &self.qh, ());
            let wl = pool.create_buffer(
                0,
                ready.width as i32,
                ready.height as i32,
                stride as i32,
                ready.format,
                &self.qh,
                (),
            );
            pool.destroy();
            self.buffers.push(Buffer {
                wl,
                pixels: Arc::new(Mapping { ptr: ptr.cast(), len: size }),
                busy: Arc::new(AtomicBool::new(false)),
            });
        }
        self.buffer_format = Some((ready.width, ready.height, ready.format));
        Ok(())
    }

    /// Asks for a frame, unless the flow limit says skip: the compositor keeps the damage, so
    /// the frame after an answer shows the desktop as it is by then.
    pub(crate) fn start_frame(&mut self, stream: &Stream) {
        if stream.unanswered_hello.is_some()
            || stream.output_pending
            || stream.unanswered() >= proto::MAX_UNANSWERED
            || self.applying.is_some()
        {
            return;
        }
        let Some(capture) = self.capture.as_mut() else {
            return;
        };
        let Some(ready) = capture.ready else { return };
        if capture.frame.is_some() || capture.retry_at.is_some() {
            return;
        }
        if self.buffer_format != Some((ready.width, ready.height, ready.format)) {
            return;
        }
        let Some(i) = self.buffers.iter().position(|b| !b.busy.load(Ordering::Acquire)) else {
            return;
        };
        let frame = capture.session.create_frame(&self.qh, capture.id);
        frame.attach_buffer(&self.buffers[i].wl);
        frame.damage_buffer(0, 0, ready.width as i32, ready.height as i32);
        frame.capture();
        capture.frame = Some(frame);
        capture.frame_buffer = i;
        capture.frame_time = None;
    }

    fn on_frame_ready(&mut self, stream: &mut Stream) {
        let Some(capture) = self.capture.as_mut() else {
            return;
        };
        let Some(ready) = capture.ready else { return };
        let Some(frame) = capture.frame.take() else {
            return;
        };
        frame.destroy();
        capture.fresh = false;
        let buffer = &self.buffers[capture.frame_buffer];
        buffer.busy.store(true, Ordering::Release);
        stream.issued += 1;
        let _ = stream.items.send(Item::Frame(Captured {
            pixels: buffer.pixels.clone(),
            busy: buffer.busy.clone(),
            width: ready.width & !1,
            height: ready.height & !1,
            stride: ready.width * 4,
            order: ready.order,
            pts: capture.frame_time.unwrap_or_else(now_us),
        }));
    }

    /// Input in the stream's pixels: the virtual pointer takes a position over an extent, so the
    /// stream's size stands for the output whatever its scale.
    pub(crate) fn on_input(&mut self, input: Input, (width, height, scale): (u32, u32, f64)) {
        let time = now_ms();
        match input {
            Input::Motion { x, y } => self.move_pointer(time, x, y, width, height),
            Input::Button { x, y, button, pressed } => {
                self.move_pointer(time, x, y, width, height);
                let state = if pressed { ButtonState::Pressed } else { ButtonState::Released };
                self.pointer.button(time, button, state);
                self.pointer.frame();
                if pressed {
                    self.held_buttons.insert(button);
                } else {
                    self.held_buttons.remove(&button);
                }
            }
            Input::Axis { x, y, source, stop, dx, dy, v120x, v120y } => {
                // GTK keeps a frame's axis events back when the frame also has a motion, and never
                // scrolls (docs/gui-protocol.md, POINTER_AXIS): move_pointer's frame is its own.
                self.move_pointer(time, x, y, width, height);
                self.scroll(time, source, stop, (dx as f64 / scale, dy as f64 / scale), (v120x, v120y));
            }
            Input::Key { key, pressed } => {
                let state = if pressed { KeyState::Pressed } else { KeyState::Released };
                self.keyboard_device.key(time, key, state.into());
                if pressed {
                    self.held_keys.insert(key);
                } else {
                    self.held_keys.remove(&key);
                }
            }
            Input::Modifiers(mods) => self.keyboard.set_mods(&self.keyboard_device, mods),
        }
    }

    fn move_pointer(&mut self, time: u32, x: f32, y: f32, width: u32, height: u32) {
        if width == 0 || height == 0 {
            return;
        }
        let at = (x.max(0.0).round() as u32).min(width - 1);
        let bt = (y.max(0.0).round() as u32).min(height - 1);
        if self.position == Some((at, bt)) {
            return;
        }
        self.position = Some((at, bt));
        self.pointer.motion_absolute(time, at, bt, width, height);
        self.pointer.frame();
    }

    fn scroll(&mut self, time: u32, source: u8, stop: u8, (dx, dy): (f64, f64), (v120x, v120y): (i32, i32)) {
        let source = match source {
            0 => AxisSource::Wheel,
            1 => AxisSource::Finger,
            2 => AxisSource::Continuous,
            3 => AxisSource::WheelTilt,
            other => {
                eprintln!("an axis source of {other}");
                return;
            }
        };
        let wheel = matches!(source, AxisSource::Wheel | AxisSource::WheelTilt);
        self.pointer.axis_source(source);
        let steps_x = whole_steps(&mut self.v120_rest.0, v120x);
        let steps_y = whole_steps(&mut self.v120_rest.1, v120y);
        for (axis, delta, steps, stop_bit) in
            [(Axis::HorizontalScroll, dx, steps_x, 1u8), (Axis::VerticalScroll, dy, steps_y, 2u8)]
        {
            if wheel && steps != 0 {
                self.pointer.axis_discrete(time, axis, steps as f64 * AXIS_PER_STEP, steps);
            } else if !wheel && delta != 0.0 {
                self.pointer.axis(time, axis, delta);
            }
            if stop & stop_bit != 0 {
                self.pointer.axis_stop(time, axis);
            }
        }
        self.pointer.frame();
    }

    /// Everything the app held goes up as its stream ends.
    pub(crate) fn release_input(&mut self) {
        let time = now_ms();
        for key in std::mem::take(&mut self.held_keys) {
            self.keyboard_device.key(time, key, KeyState::Released.into());
        }
        let buttons = std::mem::take(&mut self.held_buttons);
        for button in &buttons {
            self.pointer.button(time, *button, ButtonState::Released);
        }
        if !buttons.is_empty() {
            self.pointer.frame();
        }
        self.keyboard.set_mods(&self.keyboard_device, 0);
        self.v120_rest = (0, 0);
    }

    /// An `ime` from the app, as one input-method commit, in order.
    pub(crate) fn on_ime(&mut self, m: Ime) {
        self.im.queue.push_back(m);
        self.send_next_ime();
    }

    fn send_next_ime(&mut self) {
        while !self.im.checking {
            let Some(m) = self.im.queue.front() else {
                return;
            };
            // An edit of a session gone by was meant for text that isn't there.
            if m.session == 0 || m.session != self.im.session || !self.im.current.active {
                self.im.queue.pop_front();
                continue;
            }
            if m.delete_before != 0 || m.delete_after != 0 {
                self.input_method.delete_surrounding_text(m.delete_before, m.delete_after);
            }
            if !m.commit.is_empty() {
                self.input_method.commit_string(m.commit.clone());
            }
            if !m.preedit.is_empty() {
                let end = m.preedit.len() as i32;
                let begin = m.preedit_cursor_begin.unwrap_or(end);
                let cursor_end = m.preedit_cursor_end.unwrap_or(end);
                self.input_method.set_preedit_string(m.preedit.clone(), begin, cursor_end);
            }
            self.input_method.commit(self.im.dones);
            self.im.sent_serial = m.serial;
            self.im.checking = true;
            self.im.crossed = false;
            self.conn.display().sync(&self.qh, ());
        }
    }

    /// The compositor has read the commit: it landed unless a `done` crossed it.
    fn on_ime_checked(&mut self) {
        self.im.checking = false;
        if !self.im.crossed {
            self.im.queue.pop_front();
        }
        self.send_next_ime();
    }

    /// Sends the app the text input's state, when it's new. `replay` is a new stream's start, which
    /// says nothing unless a text input is up.
    fn publish_text_input(&mut self, stream: &Stream, replay: bool) {
        let im = &mut self.im;
        if replay {
            if !im.current.active {
                return;
            }
            im.sessions += 1;
            im.session = im.sessions;
        }
        let c = &im.current;
        let msg = if c.active {
            let (text, cursor, anchor) = match &c.surrounding {
                Some((text, cursor, anchor)) => (Value::from(text.as_str()), *cursor, *anchor),
                None => (Value::Null, 0, 0),
            };
            let hints: Vec<&str> =
                HINTS.iter().enumerate().filter(|(bit, _)| c.hint & (1 << bit) != 0).map(|(_, h)| *h).collect();
            json!({
                "type": "text-input", "window": 1, "session": im.session, "applied": im.applied,
                "text": text, "cursor": cursor, "anchor": anchor,
                "cause": if c.cause_input_method { "input-method" } else { "other" },
                "purpose": PURPOSES.get(c.purpose as usize).copied().unwrap_or("normal"),
                "hints": hints, "cursorRect": null,
            })
        } else {
            json!({
                "type": "text-input", "window": 0, "session": 0, "applied": 0, "text": null,
                "cursor": 0, "anchor": 0, "cause": "other", "purpose": "normal", "hints": [], "cursorRect": null,
            })
        };
        if im.sent.as_ref() != Some(&msg) {
            stream.send(proto::json_frame(&msg));
            im.sent = Some(msg);
        }
    }

    /// The input method's `done`: its state takes effect, and it counts for every commit after.
    fn on_im_done(&mut self, stream: Option<&Stream>) {
        let im = &mut self.im;
        im.dones = im.dones.wrapping_add(1);
        im.crossed = true;
        let was_active = im.current.active;
        im.current = im.pending.clone();
        im.applied = im.sent_serial;
        if im.current.active && (!was_active || im.activated) {
            im.sessions += 1;
            im.session = im.sessions;
        }
        if !im.current.active {
            im.session = 0;
        }
        im.activated = false;
        if let Some(stream) = stream
            && stream.unanswered_hello.is_none()
        {
            self.publish_text_input(stream, false);
        }
    }
}

/// Adds `v120` to what `rest` holds, and returns the whole steps, keeping the remainder.
fn whole_steps(rest: &mut i32, v120: i32) -> i32 {
    *rest += v120;
    let steps = *rest / V120_PER_STEP;
    *rest -= steps * V120_PER_STEP;
    steps
}

/// Wayland events that carry nothing this bridge reads.
macro_rules! ignore_events {
    ($($iface:ty),* $(,)?) => {
        $(impl Dispatch<$iface, ()> for Bridge {
            fn event(_: &mut Self, _: &$iface, _: <$iface as Proxy>::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {}
        })*
    };
}

ignore_events!(
    wl_seat::WlSeat,
    WlShm,
    wl_output::WlOutput,
    wl_shm_pool::WlShmPool,
    wl_buffer::WlBuffer,
    ExtOutputImageCaptureSourceManagerV1,
    ExtImageCaptureSourceV1,
    ExtImageCopyCaptureManagerV1,
    ZwlrVirtualPointerManagerV1,
    ZwlrVirtualPointerV1,
    ZwpVirtualKeyboardManagerV1,
    ZwpVirtualKeyboardV1,
    ZwpInputMethodManagerV2,
    ZwlrOutputConfigurationHeadV1,
    ZwlrOutputModeV1,
);

impl Dispatch<wl_callback::WlCallback, ()> for Bridge {
    fn event(
        state: &mut Self,
        _: &wl_callback::WlCallback,
        event: wl_callback::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        if let wl_callback::Event::Done { .. } = event
            && let Some(d) = state.desktop.as_mut()
        {
            d.on_ime_checked();
        }
    }
}

impl Dispatch<wl_registry::WlRegistry, GlobalListContents> for Bridge {
    fn event(
        _: &mut Self,
        _: &wl_registry::WlRegistry,
        _: wl_registry::Event,
        _: &GlobalListContents,
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
    }
}

impl Dispatch<ZwlrOutputManagerV1, ()> for Bridge {
    fn event(
        state: &mut Self,
        _: &ZwlrOutputManagerV1,
        event: zwlr_output_manager_v1::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        let Some(d) = state.desktop.as_mut() else {
            return;
        };
        match event {
            zwlr_output_manager_v1::Event::Head { head } => {
                d.head.get_or_insert(head);
            }
            zwlr_output_manager_v1::Event::Done { serial } => {
                d.config_serial = serial;
                if d.applying.is_none()
                    && let Some(next) = d.next_apply.take()
                {
                    d.request_output(next.0, next.1, next.2);
                }
            }
            _ => {}
        }
    }

    event_created_child!(Bridge, ZwlrOutputManagerV1, [
        zwlr_output_manager_v1::EVT_HEAD_OPCODE => (ZwlrOutputHeadV1, ()),
    ]);
}

impl Dispatch<ZwlrOutputHeadV1, ()> for Bridge {
    fn event(
        state: &mut Self,
        head: &ZwlrOutputHeadV1,
        event: zwlr_output_head_v1::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        if let zwlr_output_head_v1::Event::Finished = event
            && let Some(d) = state.desktop.as_mut()
            && d.head.as_ref() == Some(head)
        {
            d.head = None;
        }
    }

    event_created_child!(Bridge, ZwlrOutputHeadV1, [
        zwlr_output_head_v1::EVT_MODE_OPCODE => (ZwlrOutputModeV1, ()),
    ]);
}

impl Dispatch<ZwlrOutputConfigurationV1, ()> for Bridge {
    fn event(
        state: &mut Self,
        config: &ZwlrOutputConfigurationV1,
        event: zwlr_output_configuration_v1::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        let Some(d) = state.desktop.as_mut() else {
            return;
        };
        let Some(applied) = d.applying.take() else {
            return;
        };
        match event {
            zwlr_output_configuration_v1::Event::Succeeded => d.size = Some(applied),
            zwlr_output_configuration_v1::Event::Failed => {
                eprintln!("the desktop refused the output {applied:?}")
            }
            // Its serial was stale: the latest goes again, with the serial known by now.
            zwlr_output_configuration_v1::Event::Cancelled => {
                d.next_apply.get_or_insert(applied);
            }
            _ => return,
        }
        config.destroy();
        match d.next_apply.take() {
            Some(next) => d.request_output(next.0, next.1, next.2),
            None => d.new_capture(),
        }
    }
}

impl Dispatch<ExtImageCopyCaptureSessionV1, u64> for Bridge {
    fn event(
        state: &mut Self,
        _: &ExtImageCopyCaptureSessionV1,
        event: ext_image_copy_capture_session_v1::Event,
        id: &u64,
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        let Some(capture) = state.desktop.as_mut().and_then(|d| d.capture.as_mut()).filter(|c| c.id == *id) else {
            return;
        };
        use ext_image_copy_capture_session_v1::Event;
        match event {
            Event::BufferSize { width, height } => capture.constraints.size = Some((width, height)),
            Event::ShmFormat { format: WEnum::Value(format) } => {
                let order = match format {
                    Format::Xrgb8888 | Format::Argb8888 => PixelOrder::Xrgb,
                    Format::Xbgr8888 | Format::Abgr8888 => PixelOrder::Xbgr,
                    _ => return,
                };
                // Without alpha where it's offered: nothing here reads it.
                if capture.constraints.format.is_none() || matches!(format, Format::Xrgb8888 | Format::Xbgr8888) {
                    capture.constraints.format = Some((format, order));
                }
            }
            Event::Done => match (capture.constraints.size, capture.constraints.format) {
                (Some((width, height)), Some((format, order))) => {
                    capture.ready = Some(Ready { width, height, format, order });
                    capture.constraints = Constraints::default();
                }
                _ => eprintln!("the capture session offers no format this bridge converts"),
            },
            // The output went; its replacement's new session is the retry's.
            Event::Stopped => capture.retry_at = Some(Instant::now() + RETRY),
            _ => {}
        }
    }
}

impl Dispatch<ExtImageCopyCaptureFrameV1, u64> for Bridge {
    fn event(
        state: &mut Self,
        _: &ExtImageCopyCaptureFrameV1,
        event: ext_image_copy_capture_frame_v1::Event,
        id: &u64,
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        let Self { desktop, stream, .. } = state;
        let Some(d) = desktop.as_mut() else { return };
        if d.capture.as_ref().is_none_or(|c| c.id != *id) {
            return;
        }
        use ext_image_copy_capture_frame_v1::Event;
        match event {
            Event::PresentationTime { tv_sec_hi, tv_sec_lo, tv_nsec } => {
                let secs = (tv_sec_hi as u64) << 32 | tv_sec_lo as u64;
                if let Some(c) = d.capture.as_mut() {
                    c.frame_time = Some(secs * 1_000_000 + tv_nsec as u64 / 1000);
                }
            }
            Event::Ready => {
                if let Some(stream) = stream.as_mut() {
                    d.on_frame_ready(stream);
                }
            }
            Event::Failed { reason } => {
                let Some(c) = d.capture.as_mut() else { return };
                if let Some(frame) = c.frame.take() {
                    frame.destroy();
                }
                // The session's own events follow a change of constraints.
                match reason {
                    WEnum::Value(FailureReason::BufferConstraints) => {}
                    other => {
                        eprintln!("a capture failed: {other:?}");
                        c.retry_at = Some(Instant::now() + RETRY);
                    }
                }
            }
            _ => {}
        }
    }
}

impl Dispatch<ZwpInputMethodV2, ()> for Bridge {
    fn event(
        state: &mut Self,
        _: &ZwpInputMethodV2,
        event: zwp_input_method_v2::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        let Self { desktop, stream, .. } = state;
        let Some(d) = desktop.as_mut() else { return };
        use zwp_input_method_v2::Event;
        match event {
            Event::Activate => {
                // Each activation starts from nothing.
                d.im.pending = ImFields { active: true, ..Default::default() };
                d.im.activated = true;
            }
            Event::Deactivate => d.im.pending.active = false,
            Event::SurroundingText { text, cursor, anchor } => d.im.pending.surrounding = Some((text, cursor, anchor)),
            Event::TextChangeCause { cause } => d.im.pending.cause_input_method = u32::from(cause) == 0,
            Event::ContentType { hint, purpose } => {
                d.im.pending.hint = hint.into();
                d.im.pending.purpose = purpose.into();
            }
            Event::Done => d.on_im_done(stream.as_ref()),
            Event::Unavailable => {
                eprintln!("the seat already has an input method: text-input stays silent")
            }
            _ => {}
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn whole_steps_keeps_the_remainder() {
        let mut rest = 0;
        assert_eq!(whole_steps(&mut rest, 60), 0);
        assert_eq!(whole_steps(&mut rest, 60), 1);
        assert_eq!(rest, 0);
        assert_eq!(whole_steps(&mut rest, -300), -2);
        assert_eq!(rest, -60);
    }
}
