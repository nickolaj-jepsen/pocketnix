//! A long text goes to its client in parts, as the client reads them (docs/gui-protocol.md, Typing
//! text and `ime`): what a client's full socket and a few KB more don't hold disconnects it. And an
//! `ime` waits until its client has read the input before it, which GTK's would overtake.

use std::collections::VecDeque;
use std::os::fd::AsRawFd;
use std::os::unix::net::UnixStream;
use std::time::Duration;

use serde::Deserialize;
use smithay::reexports::calloop::Interest;
use smithay::reexports::calloop::Mode;
use smithay::reexports::calloop::PostAction;
use smithay::reexports::calloop::RegistrationToken;
use smithay::reexports::calloop::generic::Generic;
use smithay::reexports::calloop::timer::TimeoutAction;
use smithay::reexports::calloop::timer::Timer;
use smithay::reexports::wayland_server::Resource;
use smithay::utils::SERIAL_COUNTER;
use smithay::wayland::shell::xdg::ShellClient;
use tracing::warn;

use pocketnix_common::ime::Ime;
use pocketnix_common::xkb_text::Step;
use pocketnix_common::xkb_text::Typing;

use crate::protocol;
use crate::state::ClientState;
use crate::state::State;

/// How long a client may leave its socket full before the rest of its text is dropped.
const STALL: Duration = Duration::from_secs(5);
/// How long an `ime` waits for a client that doesn't answer, and with it all input to every window.
const UNANSWERED: Duration = Duration::from_secs(1);
/// Steps in one turn of the event loop, which the other clients and the app wait for.
const STEPS: usize = 8;

#[derive(Deserialize, Default)]
#[serde(default)]
pub struct TextMsg {
    pub window: u32,
    pub text: String,
}

/// A text on its way.
enum Text {
    Typed(u32, Typing),
    Ime(VecDeque<Ime>),
}

/// A text that isn't all out, and what waits for its end.
#[derive(Default)]
pub struct Pending {
    text: Option<Text>,
    /// The frames the app sent since that must not overtake it: connection, type and payload.
    held: VecDeque<(u64, u8, Vec<u8>)>,
    /// Waiting for the client to read: its socket's source and the [STALL] timer.
    wait: Option<(RegistrationToken, RegistrationToken)>,
    /// There was input that no client has been asked about since.
    pub unread: bool,
    /// The client an `ime` waits for, to answer a ping, and the [UNANSWERED] timer.
    asked: Option<(ShellClient, RegistrationToken)>,
}

impl State {
    /// The `text` message: types `text` into `window` as key presses.
    pub fn type_text(&mut self, m: TextMsg) {
        if self.focus_window(m.window) {
            self.pending.unread = true;
            self.pending.text = Some(Text::Typed(m.window, Typing::new(&m.text)));
            self.send_on(false);
        }
    }

    /// The `ime` message.
    pub fn on_ime(&mut self, m: Ime) {
        let wanted = self.ime_target(&m).is_some();
        let pieces = m.pieces().into();
        if wanted && self.ask() {
            self.pending.text = Some(Text::Ime(pieces));
        } else {
            self.send_pieces(pieces);
        }
    }

    fn send_pieces(&mut self, mut pieces: VecDeque<Ime>) {
        if pieces.len() == 1
            && let Some(m) = pieces.pop_front()
        {
            return self.send_ime(m, true);
        }
        self.pending.text = Some(Text::Ime(pieces));
        self.send_on(false);
    }

    /// Asks the keyboard's client whether it has read its input; false when there's no need or no
    /// answer to be had. GTK queues keys and clicks but takes a `done` as it reads it. It reads no
    /// more until its queue is empty, so what's sent after its answer comes after all of that.
    fn ask(&mut self) -> bool {
        if !std::mem::take(&mut self.pending.unread) {
            return false;
        }
        let Some(focus) = self.seat.get_keyboard().and_then(|k| k.current_focus()) else { return false };
        let toplevels = self.xdg_shell_state.toplevel_surfaces();
        let Some(toplevel) = toplevels.iter().find(|t| t.wl_surface().id().same_client_as(&focus.id())) else { return false };
        let client = toplevel.client();
        // Fails when a client that has kept an `ime` waiting for too long still hasn't answered.
        if client.send_ping(SERIAL_COUNTER.next_serial()).is_err() {
            return false;
        }
        let timer = self.lh.insert_source(Timer::from_duration(UNANSWERED), |_, _, state| {
            state.pending.asked = None;
            state.send_asked();
            TimeoutAction::Drop
        });
        match timer {
            Ok(timer) => self.pending.asked = Some((client, timer)),
            Err(e) => warn!("the ping's timer: {e}"),
        }
        self.pending.asked.is_some()
    }

    /// `client` answered a ping, or is gone.
    pub fn answered(&mut self, client: &ShellClient) {
        if let Some((_, timer)) = self.pending.asked.take_if(|(c, _)| c == client) {
            self.lh.remove(timer);
            self.send_asked();
        }
    }

    fn send_asked(&mut self) {
        if let Some(Text::Ime(pieces)) = self.pending.text.take() {
            self.send_pieces(pieces);
        }
        self.take_held();
    }

    /// Drops what's left of an `ime`, whose session and serial are a past connection's.
    pub fn drop_ime(&mut self) {
        if !matches!(self.pending.text, Some(Text::Ime(_))) {
            return;
        }
        self.pending.text = None;
        if let Some((_, timer)) = self.pending.asked.take() {
            self.lh.remove(timer);
        }
        if let Some((source, timer)) = self.pending.wait.take() {
            self.lh.remove(source);
            self.lh.remove(timer);
        }
    }

    /// Whether the frame has to wait for a text that isn't all out; if so it's kept.
    pub fn held_back(&mut self, conn: u64, ty: u8, payload: &[u8], json_type: &str) -> bool {
        let ordered = match ty {
            protocol::JSON => matches!(json_type, "text" | "ime" | "keyboard-layout" | "window"),
            _ => protocol::is_input(ty),
        };
        let hold = ordered && self.pending.text.is_some();
        if hold {
            self.pending.held.push_back((conn, ty, payload.to_vec()));
        }
        hold
    }

    /// Forgets what a connection that's gone still had waiting.
    pub fn forget_held(&mut self, conn: u64) {
        self.pending.held.retain(|(c, ..)| *c != conn);
    }

    /// Sends what the client has room for, and waits for more when that isn't all. `give_up` when it
    /// takes no more.
    fn send_on(&mut self, give_up: bool) {
        let Some(mut text) = self.pending.text.take() else { return };
        let mut steps = 0;
        loop {
            let socket = if !give_up && self.still_wanted(&text) { self.focused_socket() } else { None };
            match socket {
                Some(socket) if steps == STEPS || !writable(&socket) => {
                    self.pending.text = Some(text);
                    return self.wait_for(socket);
                }
                Some(_) => {}
                None => {
                    if text.stop() {
                        warn!("the client takes no more of a long text: the rest is dropped");
                    }
                }
            }
            steps += 1;
            if !self.send_part(&mut text) {
                return;
            }
        }
    }

    fn still_wanted(&mut self, text: &Text) -> bool {
        match text {
            Text::Typed(window, _) => self.focus_window(*window),
            Text::Ime(pieces) => pieces.front().is_some_and(|m| self.ime_target(m).is_some()),
        }
    }

    /// Sends the next part; false when there was none.
    fn send_part(&mut self, text: &mut Text) -> bool {
        let typing = match text {
            Text::Typed(_, typing) => typing,
            Text::Ime(pieces) => {
                let Some(m) = pieces.pop_front() else { return false };
                self.send_ime(m, pieces.is_empty());
                return true;
            }
        };
        let Some(keyboard) = self.seat.get_keyboard() else { return false };
        match self.next_step(&keyboard, typing) {
            Some(Step::Press(strokes)) => strokes.into_iter().for_each(|s| self.press(&keyboard, s)),
            Some(Step::Keymap(keymap)) => self.swap_keymap(&keyboard, keymap),
            None => {
                if typing.dropped() > 0 {
                    warn!("typing: no key for {} characters", typing.dropped());
                }
                return false;
            }
        }
        true
    }

    /// The keyboard's client's socket; None when there is none, or it's gone.
    fn focused_socket(&self) -> Option<UnixStream> {
        let client = self.seat.get_keyboard()?.current_focus()?.client()?;
        client.get_data::<ClientState>()?.socket()
    }

    fn wait_for(&mut self, socket: UnixStream) {
        let source = Generic::new(socket, Interest::WRITE, Mode::Level);
        let writable = self.lh.insert_source(source, |_, _, state| {
            if let Some((_, timer)) = state.pending.wait.take() {
                state.lh.remove(timer);
            }
            state.resume(false);
            Ok(PostAction::Remove)
        });
        let writable = match writable {
            Ok(token) => token,
            Err(e) => {
                warn!("waiting for a client to read: {e}");
                return self.send_on(true);
            }
        };
        let stall = self.lh.insert_source(Timer::from_duration(STALL), |_, _, state| {
            if let Some((source, _)) = state.pending.wait.take() {
                state.lh.remove(source);
            }
            state.resume(true);
            TimeoutAction::Drop
        });
        match stall {
            Ok(timer) => self.pending.wait = Some((writable, timer)),
            Err(e) => {
                warn!("the stall timer: {e}");
                self.lh.remove(writable);
                self.send_on(true);
            }
        }
    }

    /// Sends on, and once it's all out takes the frames that waited for that.
    fn resume(&mut self, give_up: bool) {
        self.send_on(give_up);
        self.take_held();
    }

    fn take_held(&mut self) {
        while self.pending.text.is_none()
            && let Some((conn, ty, payload)) = self.pending.held.pop_front()
        {
            self.take_frame(conn, ty, &payload);
        }
    }
}

impl Text {
    /// Leaves out what's to come; whether that's anything.
    fn stop(&mut self) -> bool {
        match self {
            Text::Typed(_, typing) => typing.stop() > 0,
            Text::Ime(pieces) => !std::mem::take(pieces).is_empty(),
        }
    }
}

/// Whether a socket has room. The kernel says so while less than a quarter of it is in use, so a
/// step always fits.
fn writable(socket: &UnixStream) -> bool {
    let mut fd = libc::pollfd { fd: socket.as_raw_fd(), events: libc::POLLOUT, revents: 0 };
    // SAFETY: one live pollfd, and no wait.
    unsafe { libc::poll(&mut fd, 1, 0) > 0 }
}
