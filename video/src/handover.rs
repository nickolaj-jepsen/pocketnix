//! The agent's side of a stream's way here: a socket that admits only root and this uid, one
//! SCM_RIGHTS message per connection, carrying the app's Hello and the stream (docs/architecture.md,
//! "The agent link").

use anyhow::Result;
use std::os::fd::OwnedFd;
use std::os::unix::net::UnixListener;
use std::time::Duration;

pub use pocketnix_common::handover::{activated_listener, peer_uid};

/// How long a peer that got past the check may take to send.
const RECEIVE_WAIT: Duration = Duration::from_secs(5);
/// More than any Hello.
const MAX_HELLO: usize = 64 << 10;

/// Accepts handovers forever, giving each to `take`. A peer other than root and this uid, or one
/// that sends no stream, goes no further than a closed connection and a log line.
pub fn serve(listener: UnixListener, take: impl Fn(OwnedFd, Vec<u8>)) {
    pocketnix_common::handover::serve(listener, RECEIVE_WAIT, MAX_HELLO, take);
}
