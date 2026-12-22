//! Shared systemd socket activation, peer credential checking, and SCM_RIGHTS handover helpers.

use anyhow::{Context, Result, bail};
use std::collections::HashMap;
use std::io::ErrorKind;
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd};
use std::os::unix::net::{UnixListener, UnixStream};
use std::time::Duration;

/// Listening sockets passed by systemd socket activation, keyed by `FileDescriptorName`.
/// The `LISTEN_*` variables are unset either way so children never inherit them.
pub fn activated_sockets() -> HashMap<String, OwnedFd> {
    let mut out = HashMap::new();
    let pid = std::env::var("LISTEN_PID")
        .ok()
        .and_then(|p| p.parse::<u32>().ok());
    let count = std::env::var("LISTEN_FDS")
        .ok()
        .and_then(|n| n.parse::<i32>().ok());
    let names = std::env::var("LISTEN_FDNAMES").unwrap_or_default();
    // SAFETY: called during single-threaded startup before anything reads the environment.
    unsafe {
        std::env::remove_var("LISTEN_PID");
        std::env::remove_var("LISTEN_FDS");
        std::env::remove_var("LISTEN_FDNAMES");
    }
    let (Some(pid), Some(count)) = (pid, count) else {
        return out;
    };
    if pid != std::process::id() {
        return out;
    }
    let names: Vec<&str> = names.split(':').collect();
    for i in 0..count {
        let fd = 3 + i;
        // SAFETY: systemd passed these descriptors to this process to own.
        unsafe {
            libc::fcntl(fd, libc::F_SETFD, libc::FD_CLOEXEC);
            out.insert(
                names.get(i as usize).unwrap_or(&"").to_string(),
                OwnedFd::from_raw_fd(fd),
            );
        }
    }
    out
}

/// The single listening socket passed by systemd socket activation.
pub fn activated_listener() -> Result<UnixListener> {
    // Counted here, as sockets of one unit share a name and so an entry of the map.
    let one = std::env::var("LISTEN_FDS").is_ok_and(|n| n == "1");
    let sockets = activated_sockets();
    if !one || sockets.len() != 1 {
        bail!("not socket-activated with one socket");
    }
    let fd = sockets.into_values().next().expect("checked len == 1");
    Ok(UnixListener::from(fd))
}

/// Whether `own`, this process's uid, admits a peer of uid `peer`.
pub fn uid_allowed(peer: libc::uid_t, own: libc::uid_t) -> bool {
    peer == 0 || peer == own
}

/// The uid of the process at the other end, as it was when it connected.
pub fn peer_uid(conn: &UnixStream) -> Result<libc::uid_t> {
    let mut cred = libc::ucred {
        pid: 0,
        uid: 0,
        gid: 0,
    };
    let mut len = std::mem::size_of::<libc::ucred>() as libc::socklen_t;
    // SAFETY: SO_PEERCRED writes a ucred of at most `len` bytes.
    let r = unsafe {
        libc::getsockopt(
            conn.as_raw_fd(),
            libc::SOL_SOCKET,
            libc::SO_PEERCRED,
            (&raw mut cred).cast(),
            &mut len,
        )
    };
    if r != 0 {
        return Err(std::io::Error::last_os_error()).context("peer credentials");
    }
    Ok(cred.uid)
}

/// Whether the peer is our own user or root (the agent).
pub fn peer_allowed(stream: &UnixStream) -> bool {
    // SAFETY: getuid can't fail.
    peer_uid(stream).is_ok_and(|peer| uid_allowed(peer, unsafe { libc::getuid() }))
}

/// Reads bytes from `stream`, also taking a single descriptor passed via `SCM_RIGHTS`.
/// Any extra descriptors are closed, and truncated messages fail with `InvalidData`.
pub fn read_with_fd(
    stream: &UnixStream,
    buf: &mut [u8],
) -> std::io::Result<(usize, Option<OwnedFd>)> {
    let mut iov = libc::iovec {
        iov_base: buf.as_mut_ptr().cast(),
        iov_len: buf.len(),
    };
    // Aligned room for a few descriptors; the kernel flags overflow with MSG_CTRUNC.
    let mut control = [0u64; 8];
    // SAFETY: an all-zero msghdr is a valid empty one, and the fields set point at live buffers.
    let mut msg: libc::msghdr = unsafe { std::mem::zeroed() };
    msg.msg_iov = &mut iov;
    msg.msg_iovlen = 1;
    msg.msg_control = control.as_mut_ptr().cast();
    msg.msg_controllen = std::mem::size_of_val(&control) as _;
    // SAFETY: msg points at iov and control, which outlive the call.
    let n = unsafe { libc::recvmsg(stream.as_raw_fd(), &mut msg, libc::MSG_CMSG_CLOEXEC) };
    if n < 0 {
        return Err(std::io::Error::last_os_error());
    }
    // Wrap every descriptor before checking errors so none leak on a bad message.
    let fds = received_fds(&msg);
    if msg.msg_flags & (libc::MSG_TRUNC | libc::MSG_CTRUNC) != 0 {
        return Err(std::io::Error::new(
            ErrorKind::InvalidData,
            "truncated message",
        ));
    }
    Ok((n as usize, fds.into_iter().next()))
}

fn received_fds(msg: &libc::msghdr) -> Vec<OwnedFd> {
    let mut out = Vec::new();
    // SAFETY: walks the control buffer recvmsg just filled, using its own macros.
    unsafe {
        let mut c = libc::CMSG_FIRSTHDR(msg);
        while !c.is_null() {
            if (*c).cmsg_level == libc::SOL_SOCKET && (*c).cmsg_type == libc::SCM_RIGHTS {
                let bytes = (*c).cmsg_len as usize - libc::CMSG_LEN(0) as usize;
                let first = libc::CMSG_DATA(c).cast::<libc::c_int>();
                for i in 0..bytes / std::mem::size_of::<libc::c_int>() {
                    out.push(OwnedFd::from_raw_fd(first.add(i).read_unaligned()));
                }
            }
            c = libc::CMSG_NXTHDR(msg, c);
        }
    }
    out
}

fn admitted(conn: &UnixStream) -> Result<()> {
    let peer = peer_uid(conn)?;
    // SAFETY: getuid can't fail.
    if !uid_allowed(peer, unsafe { libc::getuid() }) {
        bail!("uid {peer} isn't root or this user");
    }
    Ok(())
}

/// Receives a single handover (one `OwnedFd` and up to `max_hello` bytes) within `timeout`.
pub fn receive(
    conn: &UnixStream,
    timeout: Duration,
    max_hello: usize,
) -> Result<(OwnedFd, Vec<u8>)> {
    conn.set_read_timeout(Some(timeout))?;
    let mut hello = vec![0u8; max_hello];
    let (n, fd) = read_with_fd(conn, &mut hello).context("receiving")?;
    let Some(fd) = fd else {
        bail!("a message with no stream");
    };
    hello.truncate(n);
    Ok((fd, hello))
}

/// Accepts handovers forever, giving each admitted stream to `take`.
pub fn serve(
    listener: UnixListener,
    timeout: Duration,
    max_hello: usize,
    take: impl Fn(OwnedFd, Vec<u8>),
) {
    for conn in listener.incoming() {
        let conn = match conn {
            Ok(c) => c,
            Err(e) => {
                eprintln!("accepting a handover: {e}");
                continue;
            }
        };
        match admitted(&conn).and_then(|()| receive(&conn, timeout, max_hello)) {
            Ok((fd, hello)) => take(fd, hello),
            Err(e) => eprintln!("refused a handover: {e:#}"),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Write;

    #[test]
    fn only_root_and_the_same_uid_are_admitted() {
        assert!(uid_allowed(0, 1000));
        assert!(uid_allowed(1000, 1000));
        assert!(!uid_allowed(1001, 1000));
        assert!(!uid_allowed(65534, 1000));
    }

    #[test]
    fn peer_uid_matches_own_uid_on_socketpair() {
        let (a, _b) = UnixStream::pair().unwrap();
        // SAFETY: getuid can't fail.
        assert_eq!(peer_uid(&a).unwrap(), unsafe { libc::getuid() });
        assert!(peer_allowed(&a));
    }

    #[test]
    fn read_with_fd_reads_bytes_without_fd() {
        let (a, mut b) = UnixStream::pair().unwrap();
        b.write_all(b"hello").unwrap();
        let mut buf = [0u8; 16];
        let (n, fd) = read_with_fd(&a, &mut buf).unwrap();
        assert_eq!(&buf[..n], b"hello");
        assert!(fd.is_none());
    }
}
