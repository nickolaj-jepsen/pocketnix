//! The agent's side of a stream's way here: a socket that admits only root and this uid, one
//! SCM_RIGHTS message per connection, carrying the app's Hello and the stream (docs/architecture.md,
//! "The agent link").

use anyhow::{Context, Result, bail};
use std::io::IoSliceMut;
use std::mem::{size_of, zeroed};
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd};
use std::os::unix::net::{UnixListener, UnixStream};
use std::time::Duration;

/// How long a peer that got past the check may take to send.
const RECEIVE_WAIT: Duration = Duration::from_secs(5);
/// More than any Hello.
const MAX_HELLO: usize = 64 << 10;

/// The socket systemd passed: the only one it activates this with.
pub fn activated_listener() -> Result<UnixListener> {
    let pid = std::env::var("LISTEN_PID").ok().and_then(|p| p.parse::<u32>().ok());
    let count = std::env::var("LISTEN_FDS").ok().and_then(|n| n.parse::<i32>().ok());
    if pid != Some(std::process::id()) || count != Some(1) {
        bail!("not socket-activated with one socket");
    }
    // SAFETY: systemd passes its first descriptor, 3, for this process to own.
    let listener = unsafe {
        libc::fcntl(3, libc::F_SETFD, libc::FD_CLOEXEC);
        UnixListener::from_raw_fd(3)
    };
    Ok(listener)
}

/// Accepts handovers forever, giving each to `take`. A peer other than root and this uid, or one
/// that sends no stream, goes no further than a closed connection and a log line.
pub fn serve(listener: UnixListener, take: impl Fn(OwnedFd, Vec<u8>)) {
    for conn in listener.incoming() {
        let conn = match conn {
            Ok(c) => c,
            Err(e) => {
                eprintln!("accepting a handover: {e}");
                continue;
            }
        };
        match admitted(&conn).and_then(|()| receive(&conn)) {
            Ok((fd, hello)) => take(fd, hello),
            Err(e) => eprintln!("refused a handover: {e:#}"),
        }
    }
}

/// Whether `own`, this process's uid, admits a peer of uid `peer`.
fn uid_allowed(peer: libc::uid_t, own: libc::uid_t) -> bool {
    peer == 0 || peer == own
}

/// The uid of the process at the other end, as it was when it connected.
pub fn peer_uid(conn: &UnixStream) -> Result<libc::uid_t> {
    let mut cred = libc::ucred { pid: 0, uid: 0, gid: 0 };
    let mut len = size_of::<libc::ucred>() as libc::socklen_t;
    // SAFETY: SO_PEERCRED writes a ucred of at most `len` bytes.
    let r = unsafe {
        libc::getsockopt(conn.as_raw_fd(), libc::SOL_SOCKET, libc::SO_PEERCRED, (&raw mut cred).cast(), &mut len)
    };
    if r != 0 {
        return Err(std::io::Error::last_os_error()).context("peer credentials");
    }
    Ok(cred.uid)
}

fn admitted(conn: &UnixStream) -> Result<()> {
    let peer = peer_uid(conn)?;
    // SAFETY: getuid can't fail.
    if !uid_allowed(peer, unsafe { libc::getuid() }) {
        bail!("uid {peer} isn't root or this user");
    }
    Ok(())
}

fn receive(conn: &UnixStream) -> Result<(OwnedFd, Vec<u8>)> {
    conn.set_read_timeout(Some(RECEIVE_WAIT))?;
    let mut hello = vec![0u8; MAX_HELLO];
    let mut iov = [IoSliceMut::new(&mut hello)];
    // Room for the one descriptor a handover carries, aligned for cmsghdr.
    let mut control = [0u64; 8];
    // SAFETY: an all-zero msghdr is valid, and the fields set point at live buffers.
    let mut msg: libc::msghdr = unsafe { zeroed() };
    msg.msg_iov = iov.as_mut_ptr().cast();
    msg.msg_iovlen = iov.len();
    msg.msg_control = control.as_mut_ptr().cast();
    msg.msg_controllen = size_of::<[u64; 8]>();
    // SAFETY: msg describes the buffers above, which outlive the call.
    let n = unsafe { libc::recvmsg(conn.as_raw_fd(), &mut msg, libc::MSG_CMSG_CLOEXEC) };
    if n < 0 {
        return Err(std::io::Error::last_os_error()).context("receiving");
    }
    // Taken before anything can return, so a descriptor sent with a bad message is closed.
    let fds = received_fds(&msg);
    if msg.msg_flags & (libc::MSG_TRUNC | libc::MSG_CTRUNC) != 0 {
        bail!("an oversized message");
    }
    let Some(fd) = fds.into_iter().next() else {
        bail!("a message with no stream");
    };
    hello.truncate(n as usize);
    Ok((fd, hello))
}

fn received_fds(msg: &libc::msghdr) -> Vec<OwnedFd> {
    let mut out = Vec::new();
    // SAFETY: walks the control buffer recvmsg just filled, by its own macros.
    unsafe {
        let mut c = libc::CMSG_FIRSTHDR(msg);
        while !c.is_null() {
            if (*c).cmsg_level == libc::SOL_SOCKET && (*c).cmsg_type == libc::SCM_RIGHTS {
                let bytes = (*c).cmsg_len - libc::CMSG_LEN(0) as usize;
                let first = libc::CMSG_DATA(c).cast::<libc::c_int>();
                for i in 0..bytes / size_of::<libc::c_int>() {
                    out.push(OwnedFd::from_raw_fd(first.add(i).read_unaligned()));
                }
            }
            c = libc::CMSG_NXTHDR(msg, c);
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_root_and_the_same_uid_are_admitted() {
        assert!(uid_allowed(0, 1000));
        assert!(uid_allowed(1000, 1000));
        assert!(!uid_allowed(1001, 1000));
    }
}
