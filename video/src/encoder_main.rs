//! One surface's H.264 encoder for the compositor's per-window video. It's a process of its own
//! because x264 is GPL and the compositor isn't (`compositor/AGENTS.md`), and it speaks only this:
//!
//! `pocketnix-video-encoder WIDTH HEIGHT SLOTS`, with stdin a stream socket and stdout a memfd of
//! `SLOTS` pictures, each `WIDTH * HEIGHT * 4` bytes of tightly packed R, G, B, x. Each request on
//! the socket is two bytes, the slot and whether to make an IDR, and each answer is a little-endian
//! `u32` length and that many bytes of one access unit, Annex B. It exits when the socket closes.
//!
//! The compositor's other side of this is `ProcessEncoder`.

#[allow(dead_code)]
mod encoder;

use anyhow::{Context, Result, bail};
use std::io::{ErrorKind, Read, Write};
use std::os::fd::FromRawFd;
use std::os::unix::net::UnixStream;

use encoder::{Encoder, PixelOrder};

fn main() -> Result<()> {
    let mut args = std::env::args().skip(1);
    let mut number = |name: &str| -> Result<u32> {
        args.next().and_then(|a| a.parse().ok()).with_context(|| format!("{name} must be a whole number"))
    };
    let (width, height, slots) = (number("WIDTH")?, number("HEIGHT")?, number("SLOTS")?);
    if width == 0 || height == 0 || slots == 0 {
        bail!("{width}x{height} in {slots} slots is nothing to encode");
    }
    let slot_size = width as usize * height as usize * 4;
    let len = slot_size * slots as usize;
    // SAFETY: the memfd of this protocol, sized by the compositor, which keeps it mapped too. A
    // shorter one would fault here rather than corrupt anything: this process only reads it.
    let pictures = unsafe { libc::mmap(std::ptr::null_mut(), len, libc::PROT_READ, libc::MAP_SHARED, 1, 0) };
    if pictures == libc::MAP_FAILED {
        bail!("mapping the pictures: {}", std::io::Error::last_os_error());
    }
    // SAFETY: stdin is this protocol's socket, and nothing else here uses it.
    let mut socket = unsafe { UnixStream::from_raw_fd(0) };
    let mut encoder = Encoder::new(width.next_multiple_of(2), height.next_multiple_of(2), 0)?;
    loop {
        let mut request = [0u8; 2];
        match socket.read_exact(&mut request) {
            Ok(()) => {}
            Err(e) if e.kind() == ErrorKind::UnexpectedEof => return Ok(()),
            Err(e) => return Err(e).context("reading a request"),
        }
        let [slot, idr] = request;
        if slot as u32 >= slots {
            bail!("slot {slot} of {slots}");
        }
        // SAFETY: within the mapping; the compositor leaves a slot alone until it's answered.
        let picture = unsafe { pictures.cast::<u8>().add(slot as usize * slot_size) };
        encoder.convert_padded(picture, width * 4, PixelOrder::Xbgr, width, height)?;
        let (unit, _) = encoder.encode(idr != 0)?;
        socket.write_all(&(unit.len() as u32).to_le_bytes())?;
        socket.write_all(unit)?;
    }
}
