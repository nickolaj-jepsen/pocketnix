//! Typed text goes to its client in slices, as the client reads them (docs/gui-protocol.md, Typing
//! text): what a client's full socket and a few KB more don't hold disconnects it.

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
use tracing::warn;

use pocketnix_common::xkb_text::Step;
use pocketnix_common::xkb_text::Typing;

use crate::protocol;
use crate::state::ClientState;
use crate::state::State;

/// How long a client may leave its socket full before the rest of its text is dropped.
const STALL: Duration = Duration::from_secs(5);
/// Steps in one turn of the event loop, which the other clients and the app wait for.
const STEPS: usize = 8;

#[derive(Deserialize, Default)]
#[serde(default)]
pub struct TextMsg {
    pub window: u32,
    pub text: String,
}

/// A text not all typed yet, and what waits for its end.
#[derive(Default)]
pub struct Pending {
    text: Option<(u32, Typing)>,
    /// The frames the app sent since that must not overtake it: connection, type and payload.
    held: VecDeque<(u64, u8, Vec<u8>)>,
    /// Waiting for the client to read: its socket's source and the [STALL] timer.
    wait: Option<(RegistrationToken, RegistrationToken)>,
}

impl State {
    /// The `text` message: types `text` into `window` as key presses.
    pub fn type_text(&mut self, m: TextMsg) {
        if self.focus_window(m.window) {
            self.pending.text = Some((m.window, Typing::new(&m.text)));
            self.type_on(false);
        }
    }

    /// Whether the frame has to wait for a text that's still being typed; if so it's kept.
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

    /// Types what the client has room for, and waits for more when that isn't all. `give_up` when
    /// it takes no more.
    fn type_on(&mut self, give_up: bool) {
        let Some((window, mut typing)) = self.pending.text.take() else { return };
        let Some(keyboard) = self.seat.get_keyboard() else { return };
        let mut steps = 0;
        loop {
            let socket = if !give_up && self.focus_window(window) { self.focused_socket() } else { None };
            match socket {
                Some(socket) if steps == STEPS || !writable(&socket) => {
                    self.pending.text = Some((window, typing));
                    return self.wait_for(socket);
                }
                Some(_) => {}
                None => {
                    let left = typing.stop();
                    if left > 0 {
                        warn!("typing: window {window} takes no more: {left} characters dropped");
                    }
                }
            }
            steps += 1;
            match self.next_step(&keyboard, &mut typing) {
                Some(Step::Press(strokes)) => strokes.into_iter().for_each(|s| self.press(&keyboard, s)),
                Some(Step::Keymap(keymap)) => self.swap_keymap(&keyboard, keymap),
                None => break,
            }
        }
        if typing.dropped() > 0 {
            warn!("typing: no key for {} characters", typing.dropped());
        }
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
                warn!("typing: waiting for the client: {e}");
                return self.type_on(true);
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
                warn!("typing: the stall timer: {e}");
                self.lh.remove(writable);
                self.type_on(true);
            }
        }
    }

    /// Types on, and once it's all typed takes the frames that waited for that.
    fn resume(&mut self, give_up: bool) {
        self.type_on(give_up);
        while self.pending.text.is_none()
            && let Some((conn, ty, payload)) = self.pending.held.pop_front()
        {
            self.take_frame(conn, ty, &payload);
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
