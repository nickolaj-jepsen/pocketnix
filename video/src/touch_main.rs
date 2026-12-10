//! The touch helper: the only holder of the guest's touchscreen, so that the session user can touch
//! its desktop without being able to make input devices of its own (docs/architecture.md, "Security
//! boundaries"). It runs as a system service, socket-activated, and takes contacts from the video
//! bridge in `contact`'s format, from the one user named on its command line.
//!
//! One connection is served at a time, and a new one replaces it, as a bridge that restarts would
//! want. A peer that sends anything malformed, or a contact that doesn't fit, loses its connection,
//! and its contacts are lifted as for one that hung up.

#[allow(dead_code)]
mod contact;
#[allow(dead_code)]
mod handover;
mod uinput;

use anyhow::{Context, Result, bail};
use std::ffi::CString;
use std::io::{ErrorKind, Read, Write};
use std::os::fd::AsRawFd;
use std::os::unix::net::{UnixListener, UnixStream};

use contact::{Contact, MESSAGE, READY};
use uinput::{Device, Pad};

const USAGE: &str = "usage: pocketnix-touch --user NAME\n\
    Socket-activated: the socket the video bridge connects to is the one systemd passes.";

fn uid_of(user: &str) -> Result<libc::uid_t> {
    let name = CString::new(user)?;
    // SAFETY: getpwnam takes a C string and returns null or a pointer into static storage, read at
    // once on this, the only thread.
    let pw = unsafe { libc::getpwnam(name.as_ptr()) };
    if pw.is_null() {
        bail!("no user {user}");
    }
    // SAFETY: just checked non-null.
    Ok(unsafe { (*pw).pw_uid })
}

fn options() -> Result<String> {
    let mut args = std::env::args().skip(1);
    match (args.next().as_deref(), args.next(), args.next()) {
        (Some("--user"), Some(user), None) => Ok(user),
        _ => bail!("{USAGE}"),
    }
}

struct Helper {
    uid: libc::uid_t,
    /// Made at the first admitted connection, and held until the helper exits.
    device: Option<Device>,
    pad: Pad,
    conn: Option<UnixStream>,
    /// A message's start that's yet to be followed by the rest.
    partial: Vec<u8>,
}

impl Helper {
    fn accept(&mut self, listener: &UnixListener) {
        let conn = match listener.accept() {
            Ok((c, _)) => c,
            Err(e) if e.kind() == ErrorKind::WouldBlock => return,
            Err(e) => return eprintln!("accepting: {e}"),
        };
        match self.admit(conn) {
            Ok(conn) => {
                self.drop_conn();
                self.conn = Some(conn);
            }
            Err(e) => eprintln!("refused a connection: {e:#}"),
        }
    }

    fn admit(&mut self, mut conn: UnixStream) -> Result<UnixStream> {
        let peer = handover::peer_uid(&conn)?;
        if peer != self.uid {
            bail!("uid {peer} isn't the session user's");
        }
        if self.device.is_none() {
            self.device = Some(Device::create()?);
        }
        conn.write_all(&[READY]).context("saying ready")?;
        conn.set_nonblocking(true)?;
        Ok(conn)
    }

    /// Ends the current connection, lifting what it held.
    fn drop_conn(&mut self) {
        if self.conn.take().is_none() {
            return;
        }
        self.partial.clear();
        let lifts = self.pad.cancel();
        self.write(&lifts);
    }

    fn write(&mut self, events: &[uinput::Event]) {
        if let Some(device) = self.device.as_mut()
            && let Err(e) = device.write(events)
        {
            eprintln!("{e:#}");
        }
    }

    fn read(&mut self) {
        let Some(conn) = self.conn.as_mut() else { return };
        let mut buf = [0u8; 4096];
        let n = match conn.read(&mut buf) {
            Ok(0) => return self.drop_conn(),
            Ok(n) => n,
            Err(e) if e.kind() == ErrorKind::WouldBlock || e.kind() == ErrorKind::Interrupted => return,
            Err(e) => {
                eprintln!("reading: {e}");
                return self.drop_conn();
            }
        };
        self.partial.extend_from_slice(&buf[..n]);
        let whole = self.partial.len() / MESSAGE * MESSAGE;
        let messages: Vec<u8> = self.partial.drain(..whole).collect();
        for m in messages.chunks_exact(MESSAGE) {
            let events = Contact::decode(m.try_into().expect("a whole message"))
                .map_err(anyhow::Error::msg)
                .and_then(|c| self.pad.events(c));
            match events {
                Ok(events) => self.write(&events),
                Err(e) => {
                    eprintln!("refused a message, and its connection: {e:#}");
                    return self.drop_conn();
                }
            }
        }
    }
}

fn main() -> Result<()> {
    let user = options()?;
    let uid = uid_of(&user)?;
    let listener = handover::activated_listener()?;
    listener.set_nonblocking(true)?;
    let mut helper = Helper { uid, device: None, pad: Pad::default(), conn: None, partial: Vec::new() };
    loop {
        let conn = helper.conn.as_ref().map_or(-1, AsRawFd::as_raw_fd);
        let mut fds = [
            libc::pollfd { fd: listener.as_raw_fd(), events: libc::POLLIN, revents: 0 },
            libc::pollfd { fd: conn, events: libc::POLLIN, revents: 0 },
        ];
        // SAFETY: fds is live and its length is passed; a negative fd is skipped.
        if unsafe { libc::poll(fds.as_mut_ptr(), 2, -1) } < 0 {
            let e = std::io::Error::last_os_error();
            if e.kind() == ErrorKind::Interrupted {
                continue;
            }
            return Err(e).context("polling");
        }
        if fds[1].revents != 0 {
            helper.read();
        }
        if fds[0].revents != 0 {
            helper.accept(&listener);
        }
    }
}
