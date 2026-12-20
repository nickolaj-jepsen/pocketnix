//! Length-prefixed binary/JSON wire framing shared by the compositor and video bridge.

use anyhow::{Result, bail};
use serde_json::Value;
use std::io::{ErrorKind, Read};

pub fn frame(ty: u8, payload: &[u8], max_payload: usize) -> Vec<u8> {
    debug_assert!(payload.len() <= max_payload);
    let mut out = Vec::with_capacity(5 + payload.len());
    out.push(ty);
    out.extend_from_slice(&(payload.len() as u32).to_be_bytes());
    out.extend_from_slice(payload);
    out
}

pub fn json_frame(json_ty: u8, value: &Value, max_payload: usize) -> Vec<u8> {
    frame(
        json_ty,
        &serde_json::to_vec(value).expect("a JSON value always serializes"),
        max_payload,
    )
}

pub fn json_line(value: &Value) -> Vec<u8> {
    let mut out = serde_json::to_vec(value).expect("a JSON value always serializes");
    out.push(b'\n');
    out
}

/// Reads the next frame from a blocking stream, or `None` on EOF between frames.
pub fn read_frame(r: &mut impl Read, max_payload: usize) -> Result<Option<(u8, Vec<u8>)>> {
    let mut head = [0u8; 5];
    let mut got = 0;
    while got < head.len() {
        match r.read(&mut head[got..]) {
            Ok(0) if got == 0 => return Ok(None),
            Ok(0) => bail!("the stream ended inside a frame's header"),
            Ok(n) => got += n,
            Err(e) if e.kind() == ErrorKind::Interrupted => {}
            Err(e) => return Err(e.into()),
        }
    }
    let len = u32::from_be_bytes([head[1], head[2], head[3], head[4]]) as usize;
    if len > max_payload {
        bail!("frame of {len} bytes exceeds {max_payload}");
    }
    let mut payload = vec![0; len];
    r.read_exact(&mut payload)?;
    Ok(Some((head[0], payload)))
}

/// Splits a non-blocking byte stream into frames.
pub struct FrameReader {
    buf: Vec<u8>,
    pos: usize,
    max_payload: usize,
}

impl FrameReader {
    pub fn new(max_payload: usize) -> Self {
        Self {
            buf: Vec::new(),
            pos: 0,
            max_payload,
        }
    }

    pub fn push(&mut self, data: &[u8]) {
        if self.pos > 0 && self.pos == self.buf.len() {
            self.buf.clear();
            self.pos = 0;
        }
        self.buf.extend_from_slice(data);
    }

    /// The next whole frame, or `None` until more bytes arrive.
    pub fn next_frame(&mut self) -> Result<Option<(u8, Vec<u8>)>> {
        let rest = &self.buf[self.pos..];
        if rest.len() < 5 {
            self.compact();
            return Ok(None);
        }
        let len = u32::from_be_bytes([rest[1], rest[2], rest[3], rest[4]]) as usize;
        if len > self.max_payload {
            bail!("frame of {len} bytes exceeds {}", self.max_payload);
        }
        if rest.len() < 5 + len {
            self.compact();
            return Ok(None);
        }
        let ty = rest[0];
        let payload = rest[5..5 + len].to_vec();
        self.pos += 5 + len;
        Ok(Some((ty, payload)))
    }

    fn compact(&mut self) {
        if self.pos > 0 {
            self.buf.drain(..self.pos);
            self.pos = 0;
        }
    }
}

/// Reads big-endian fields from a binary payload; trailing bytes are ignored.
pub struct Fields<'a> {
    data: &'a [u8],
}

impl<'a> Fields<'a> {
    pub fn new(data: &'a [u8]) -> Self {
        Self { data }
    }

    fn take<const N: usize>(&mut self) -> Result<[u8; N]> {
        let Some((head, rest)) = self.data.split_first_chunk::<N>() else {
            bail!("binary frame too short");
        };
        self.data = rest;
        Ok(*head)
    }

    pub fn u8(&mut self) -> Result<u8> {
        Ok(self.take::<1>()?[0])
    }

    pub fn u32(&mut self) -> Result<u32> {
        Ok(u32::from_be_bytes(self.take()?))
    }

    pub fn i32(&mut self) -> Result<i32> {
        Ok(i32::from_be_bytes(self.take()?))
    }

    pub fn u64(&mut self) -> Result<u64> {
        Ok(u64::from_be_bytes(self.take()?))
    }

    pub fn f32(&mut self) -> Result<f32> {
        Ok(f32::from_be_bytes(self.take()?))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Cursor;

    #[test]
    fn round_trips_frame_reader_and_blocking_read() {
        let bytes = [frame(1, b"abc", 64), frame(2, b"", 64)].concat();
        let mut reader = FrameReader::new(64);
        reader.push(&bytes[..3]);
        assert_eq!(reader.next_frame().unwrap(), None);
        reader.push(&bytes[3..]);
        assert_eq!(reader.next_frame().unwrap(), Some((1, b"abc".to_vec())));
        assert_eq!(reader.next_frame().unwrap(), Some((2, Vec::new())));
        assert_eq!(reader.next_frame().unwrap(), None);

        let mut cursor = Cursor::new(bytes);
        assert_eq!(
            read_frame(&mut cursor, 64).unwrap(),
            Some((1, b"abc".to_vec()))
        );
        assert_eq!(read_frame(&mut cursor, 64).unwrap(), Some((2, Vec::new())));
        assert_eq!(read_frame(&mut cursor, 64).unwrap(), None);
    }

    #[test]
    fn rejects_oversized_frame() {
        let bytes = frame(1, b"abcdef", 64);
        let mut reader = FrameReader::new(4);
        reader.push(&bytes);
        assert!(reader.next_frame().is_err());
        assert!(read_frame(&mut Cursor::new(bytes), 4).is_err());
    }

    #[test]
    fn fields_reads_big_endian_values() {
        let mut buf = Vec::new();
        buf.push(0x07);
        buf.extend_from_slice(&0x12345678u32.to_be_bytes());
        buf.extend_from_slice(&(-9i32).to_be_bytes());
        buf.extend_from_slice(&0x0102030405060708u64.to_be_bytes());
        buf.extend_from_slice(&1.5f32.to_be_bytes());
        let mut f = Fields::new(&buf);
        assert_eq!(f.u8().unwrap(), 0x07);
        assert_eq!(f.u32().unwrap(), 0x12345678);
        assert_eq!(f.i32().unwrap(), -9);
        assert_eq!(f.u64().unwrap(), 0x0102030405060708);
        assert_eq!(f.f32().unwrap(), 1.5);
        assert!(f.u8().is_err());
    }
}
