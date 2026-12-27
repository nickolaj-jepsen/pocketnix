//! The main loop: streams come and go here, and it turns the desktop's Wayland connection. Everything
//! that touches Wayland happens on this thread.

use anyhow::{Context, Result};
use serde_json::json;
use std::fs::File;
use std::io::{ErrorKind, Read, Write};
use std::os::fd::{AsRawFd, OwnedFd};
use std::os::unix::net::UnixStream;
use std::sync::Arc;
use std::sync::mpsc::Receiver;
use std::time::Duration;
use wayland_client::backend::WaylandError;
use wayland_client::globals::registry_queue_init;
use wayland_client::{Connection, EventQueue};

use crate::desktop;
use crate::input_queue::Queued;
use crate::proto::{self, Hello, Incoming};
use crate::stream::{Cmd, Cmds, Stream};
use crate::touch::Touchscreen;
use crate::wl::Desktop;

/// How long a desktop that started may take to show its output.
const HELLO_WAIT: Duration = Duration::from_secs(10);

pub struct Bridge {
    options: desktop::Options,
    cmds: Cmds,
    rx: Receiver<Cmd>,
    wake: Arc<File>,
    pub(crate) stream: Option<Stream>,
    next_generation: u64,
    pub(crate) desktop: Option<Desktop>,
    queue: Option<EventQueue<Bridge>>,
    /// Made before the desktop starts, and held until the run ends.
    touch: Option<Touchscreen>,
    /// The desktop is gone, or the app ended it: the run is over.
    done: bool,
}

impl Bridge {
    pub fn new(options: desktop::Options, cmds: Cmds, rx: Receiver<Cmd>, wake: Arc<File>) -> Self {
        Self {
            options,
            cmds,
            rx,
            wake,
            stream: None,
            next_generation: 1,
            desktop: None,
            queue: None,
            touch: None,
            done: false,
        }
    }

    /// Serves until the desktop ends. A later stream starts this process again, by its socket.
    pub fn run(mut self) -> Result<()> {
        while !self.done {
            self.take_commands();
            if self.done {
                break;
            }
            self.check_hello_deadline();
            self.look();
            self.wait();
        }
        Ok(())
    }

    fn take_commands(&mut self) {
        while let Ok(cmd) = self.rx.try_recv() {
            match cmd {
                Cmd::NewStream(fd, hello) => self.new_stream(fd, hello),
                Cmd::Message(generation, message) => {
                    if self.stream.as_ref().is_some_and(|s| s.generation == generation) {
                        self.on_message(message);
                    }
                }
                Cmd::Ended(generation) => {
                    if self.stream.as_ref().is_some_and(|s| s.generation == generation) {
                        self.end_stream();
                    }
                }
                Cmd::Look => {}
            }
            if self.done {
                return;
            }
        }
    }

    /// Takes a stream: refuses it, or makes it the one, ending any other.
    fn new_stream(&mut self, fd: OwnedFd, line: Vec<u8>) {
        let hello = match Hello::parse(&line) {
            Ok(h) => h,
            Err(e) => return refuse(fd, proto::CODE_INVALID, &format!("{e:#}")),
        };
        if !hello.codecs.iter().any(|c| c == "h264") {
            return refuse(fd, proto::CODE_INVALID, "no codec this bridge encodes");
        }
        let Some((width, height)) = proto::even_size(hello.width, hello.height) else {
            return refuse(fd, proto::CODE_INVALID, "no usable size");
        };
        self.end_stream();
        self.check_touch();
        if self.desktop.is_none()
            && let Err(e) = self.connect_desktop()
        {
            eprintln!("the desktop: {e:#}");
            return refuse(fd, proto::CODE_UNAVAILABLE, &format!("the desktop didn't start: {e:#}"));
        }
        let generation = self.next_generation;
        self.next_generation += 1;
        let stream = match Stream::start(generation, fd, hello.version, hello.max_bitrate, self.cmds.clone()) {
            Ok(s) => s,
            Err(e) => {
                eprintln!("starting a stream: {e:#}");
                return;
            }
        };
        self.stream = Some(stream);
        let d = self.desktop.as_mut().expect("just connected");
        d.begin_stream();
        d.request_output(width, height, proto::usable_scale(hello.scale));
    }

    fn connect_desktop(&mut self) -> Result<()> {
        // Before sway, whose libinput backend finds the device among those present; a client
        // started after it has the capability from the start.
        self.connect_touch();
        let running = desktop::start(&self.options)?;
        let runtime = std::env::var_os("XDG_RUNTIME_DIR").context("no XDG_RUNTIME_DIR")?;
        let socket = std::path::Path::new(&runtime).join(&running.display);
        let stream = UnixStream::connect(&socket).with_context(|| format!("connecting to {}", socket.display()))?;
        let conn = Connection::from_socket(stream)?;
        let (globals, mut queue) = registry_queue_init::<Bridge>(&conn).context("the registry")?;
        let qh = queue.handle();
        let mut desktop = Desktop::new(conn, qh, running, &globals)?;
        desktop.touch = self.touch.is_some();
        // The output manager's heads and serial, and the devices taking effect, before anything is sent.
        desktop.flush()?;
        self.desktop = Some(desktop);
        queue.roundtrip(self).context("the first round trip")?;
        self.queue = Some(queue);
        // Clients the default config starts wait for this: a device that appears after a client
        // costs it the events until its round trip.
        File::create(&self.options.input_ready)
            .with_context(|| format!("creating {}", self.options.input_ready.display()))?;
        Ok(())
    }

    fn connect_touch(&mut self) {
        if self.touch.is_none()
            && let Some(socket) = &self.options.touch_socket
        {
            match Touchscreen::connect(socket) {
                Ok(t) => self.touch = Some(t),
                Err(e) => eprintln!("no touchscreen, so Touch mode is off: {e:#}"),
            }
        }
    }

    /// Before a Hello is answered: a connection the helper dropped is replaced, once, so that
    /// `touch` in the answer is what a TOUCH_* would meet.
    fn check_touch(&mut self) {
        if self.touch.as_ref().is_some_and(|t| !t.is_alive()) {
            eprintln!("the touch helper dropped the connection");
            self.touch = None;
        }
        self.connect_touch();
        if let Some(d) = self.desktop.as_mut() {
            d.touch = self.touch.is_some();
        }
    }

    fn on_message(&mut self, message: Incoming) {
        let (Some(d), Some(stream)) = (self.desktop.as_mut(), self.stream.as_mut()) else {
            return;
        };
        match message {
            Incoming::Keyframe => d.renew_fresh_capture(),
            Incoming::Touch(event) => {
                let (width, height, _) = stream.announced;
                d.queue.push(Queued::Touch(event, (width, height)));
            }
            Incoming::Input(input) => d.queue.push(Queued::Input(input, stream.announced)),
            Incoming::Output { width, height, scale } => {
                stream.output_pending = true;
                let (keep_w, keep_h, keep_s) = stream.announced;
                let (w, h) = proto::even_size(width, height).unwrap_or((keep_w, keep_h));
                let s = if scale > 0.0 { proto::usable_scale(scale) } else { keep_s };
                d.request_output(w, h, s);
            }
            Incoming::Layout { layout, variant } => d.queue.push(Queued::Layout { layout, variant }),
            Incoming::Text(text) => d.queue.push(Queued::Text(text)),
            Incoming::Ime(ime) => d.queue.push_ime(ime),
            Incoming::Close => self.close_desktop(),
            Incoming::Presented(_) | Incoming::Skipped => {}
        }
        self.run_input();
    }

    /// Carries out the app's input as far as it may go.
    fn run_input(&mut self) {
        while let Some(item) = self.desktop.as_mut().and_then(Desktop::next_item) {
            self.carry_out(item);
        }
    }

    fn carry_out(&mut self, item: Queued) {
        let Some(d) = self.desktop.as_mut() else { return };
        match item {
            Queued::Input(input, size) => d.on_input(input, size),
            Queued::Text(text) => d.type_text(&text),
            Queued::Layout { layout, variant } => d.set_layout(layout, variant),
            Queued::Ime { piece, .. } => d.send_ime(piece),
            Queued::Touch(event, size) => {
                if let Some(touch) = self.touch.as_mut() {
                    let handled = touch.handle(event, size);
                    self.touch_handled(handled);
                }
            }
        }
    }

    /// The answer to an `ime`'s sync, which the input behind it waited for.
    pub(crate) fn ime_checked(&mut self, check: u32) {
        if let Some(d) = self.desktop.as_mut() {
            d.on_ime_checked(check);
        }
        self.run_input();
    }

    /// The app's input is over: what still waits goes out, and what's held goes up.
    fn end_input(&mut self) {
        let left = self.desktop.as_mut().map(|d| d.queue.drain()).unwrap_or_default();
        for item in left {
            self.carry_out(item);
        }
        self.release_touch();
        if let Some(d) = self.desktop.as_mut() {
            d.release_input();
        }
    }

    /// `close`: the desktop and its clients end, and then the stream.
    fn close_desktop(&mut self) {
        self.end_input();
        if let Some(d) = self.desktop.as_ref() {
            let _ = d.flush();
        }
        self.desktop = None;
        self.queue = None;
        desktop::stop(&self.options);
        if let Some(stream) = self.stream.take() {
            stream.finish();
        }
        self.done = true;
    }

    /// The desktop went by itself: the app hears `ended`, then the stream ends.
    fn desktop_gone(&mut self, why: &str) {
        eprintln!("the desktop ended: {why}");
        self.desktop = None;
        self.queue = None;
        if let Some(stream) = self.stream.take() {
            stream.send(proto::json_frame(&json!({"type": "ended"})));
            stream.finish();
        }
        self.done = true;
    }

    /// Ends the current stream, if any, keeping the desktop: its held input is released and
    /// capture stops.
    fn end_stream(&mut self) {
        if let Some(stream) = self.stream.take() {
            stream.abort();
        }
        self.end_input();
        if let Some(d) = self.desktop.as_mut() {
            d.stop_capture();
        }
    }

    fn release_touch(&mut self) {
        if let Some(touch) = self.touch.as_mut() {
            let released = touch.release();
            self.touch_handled(released);
        }
    }

    /// A helper that's gone is reconnected once; if that fails, touch is off and later answers say so.
    fn touch_handled(&mut self, result: Result<()>) {
        if let Err(e) = result {
            eprintln!("touch connection lost: {e:#}");
            self.touch = None;
            self.check_touch();
        }
    }

    /// A desktop that doesn't show its output in time gets the stream a refusal, as one that
    /// didn't start would.
    fn check_hello_deadline(&mut self) {
        let Some(stream) = &self.stream else { return };
        let Some((_, since)) = stream.unanswered_hello else {
            return;
        };
        if since.elapsed() < HELLO_WAIT {
            return;
        }
        let stream = self.stream.take().expect("just looked");
        stream.send(proto::refusal_line(proto::CODE_UNAVAILABLE, "the desktop shows no output"));
        stream.finish();
        if let Some(d) = self.desktop.as_mut() {
            d.stop_capture();
        }
    }

    /// Answers what the capture session's constraints settled, and starts a capture if the flow
    /// limit and the buffers allow.
    fn look(&mut self) {
        let (Some(d), Some(stream)) = (self.desktop.as_mut(), self.stream.as_mut()) else {
            return;
        };
        d.settle_capture(stream);
        d.start_frame(stream);
    }

    /// One turn of the Wayland connection and the commands.
    fn wait(&mut self) {
        let Some(mut queue) = self.queue.take() else {
            poll_wake(&self.wake, None, None);
            return;
        };
        let result = (|| -> Result<(), String> {
            queue.dispatch_pending(self).map_err(|e| e.to_string())?;
            if let Err(e) = queue.flush()
                && !would_block(&e)
            {
                return Err(e.to_string());
            }
            Ok(())
        })();
        if let Err(e) = result {
            return self.desktop_gone(&e);
        }
        // What dispatching asked for: capture only ever starts from look.
        self.look();
        if let Err(e) = queue.flush()
            && !would_block(&e)
        {
            return self.desktop_gone(&e.to_string());
        }
        let Some(guard) = queue.prepare_read() else {
            self.queue = Some(queue);
            return;
        };
        let timeout = self.next_timeout();
        let wl = guard.connection_fd().as_raw_fd();
        let readable = poll_wake(&self.wake, Some(wl), timeout);
        if readable {
            if let Err(e) = guard.read()
                && !would_block(&e)
            {
                return self.desktop_gone(&e.to_string());
            }
        } else {
            drop(guard);
        }
        if let Err(e) = queue.dispatch_pending(self) {
            return self.desktop_gone(&e.to_string());
        }
        self.queue = Some(queue);
    }

    fn next_timeout(&self) -> Option<Duration> {
        let hello = self
            .stream
            .as_ref()
            .and_then(|s| s.unanswered_hello)
            .map(|(_, since)| HELLO_WAIT.saturating_sub(since.elapsed()));
        let retry = self.desktop.as_ref().and_then(Desktop::retry_in);
        hello.into_iter().chain(retry).min()
    }
}

fn would_block(e: &WaylandError) -> bool {
    matches!(e, WaylandError::Io(io) if io.kind() == ErrorKind::WouldBlock)
}

/// Waits for the wake descriptor, `wl` or `timeout`; whether `wl` is readable.
fn poll_wake(wake: &Arc<File>, wl: Option<std::os::fd::RawFd>, timeout: Option<Duration>) -> bool {
    let mut fds = [
        libc::pollfd { fd: wake.as_raw_fd(), events: libc::POLLIN, revents: 0 },
        libc::pollfd { fd: wl.unwrap_or(-1), events: libc::POLLIN, revents: 0 },
    ];
    let ms = timeout.map_or(-1, |t| t.as_millis().min(i32::MAX as u128 - 1) as i32 + 1);
    // SAFETY: fds is live and its length is passed; a negative fd is skipped.
    unsafe { libc::poll(fds.as_mut_ptr(), 2, ms) };
    if fds[0].revents != 0 {
        let mut drain = [0u8; 8];
        let _ = (&**wake).read(&mut drain);
    }
    fds[1].revents != 0
}

/// Refuses a Hello on the stream itself, and closes it.
fn refuse(fd: OwnedFd, code: &str, message: &str) {
    eprintln!("refused a stream: {code}: {message}");
    let _ = File::from(fd).write_all(&proto::refusal_line(code, message));
}
