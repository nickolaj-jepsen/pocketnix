//! The stream's framing and messages, as docs/video-protocol.md has them.

use anyhow::{Context, Result, bail};
use serde::Deserialize;
use serde_json::{Value, json};
use std::io::{ErrorKind, Read, Write};

#[allow(dead_code)]
mod wire {
    include!("wire_gen.rs");
}
pub use wire::*;

/// The one window a video stream has.
const WINDOW: u32 = 1;
const UNIT_HEADER: usize = 8 + 8 + 1 + 4;
const UNIT_KEYFRAME: u8 = 1;
/// The largest output this bridge makes: buffers of it stay within what a client's may be.
const MAX_PIXELS: u64 = MAX_BUFFER_BYTES / 4;

/// The app's Hello, as far as this page reads it.
#[derive(Deserialize, Debug, Default)]
#[serde(default, rename_all = "camelCase")]
pub struct Hello {
    #[serde(rename = "type")]
    pub kind: String,
    pub version: u32,
    pub width: u32,
    pub height: u32,
    pub scale: f64,
    pub codecs: Vec<String>,
    pub max_bitrate: u64,
}

impl Hello {
    /// Parses the handover's JSON line.
    pub fn parse(line: &[u8]) -> Result<Self> {
        let hello: Self = serde_json::from_slice(line.trim_ascii_end()).context("malformed Hello")?;
        if hello.kind != "hello" || hello.version == 0 {
            bail!("not a Hello with a version");
        }
        Ok(hello)
    }
}

/// A size the desktop may have: rounded down to even, or None if that leaves nothing or too much.
pub fn even_size(width: u32, height: u32) -> Option<(u32, u32)> {
    let (w, h) = (width & !1, height & !1);
    (w > 0 && h > 0 && w as u64 * h as u64 <= MAX_PIXELS).then_some((w, h))
}

/// A scale as given, or 1 when it's no scale.
pub fn usable_scale(scale: f64) -> f64 {
    if scale.is_finite() && scale > 0.0 { scale } else { 1.0 }
}

/// The answer to a Hello, as a JSON line at the version the bridge received.
/// `touch` is whether TOUCH_* reach the desktop's clients; the field is absent otherwise.
pub fn answer_line(version: u32, width: u32, height: u32, scale: f64, instance: &str, touch: bool) -> Vec<u8> {
    let mut answer = json!({
        "type": "hello",
        "version": version,
        "agent": concat!("pocketnix-video ", env!("CARGO_PKG_VERSION")),
        "width": width,
        "height": height,
        "scale": scale,
        "codec": "h264",
        "instance": instance,
    });
    if touch {
        answer["touch"] = json!(true);
    }
    json_line(&answer)
}

/// A refusal of a Hello, as a JSON line: `code` one of `wire`'s error codes.
pub fn refusal_line(code: &str, message: &str) -> Vec<u8> {
    json_line(&json!({"type": "error", "code": code, "message": message}))
}

fn json_line(value: &Value) -> Vec<u8> {
    let mut out = serde_json::to_vec(value).expect("a JSON value always serializes");
    out.push(b'\n');
    out
}

pub fn frame(ty: u8, payload: &[u8]) -> Vec<u8> {
    debug_assert!(payload.len() <= MAX_FRAME_PAYLOAD);
    let mut out = Vec::with_capacity(5 + payload.len());
    out.push(ty);
    out.extend_from_slice(&(payload.len() as u32).to_be_bytes());
    out.extend_from_slice(payload);
    out
}

pub fn json_frame(value: &Value) -> Vec<u8> {
    frame(JSON, &serde_json::to_vec(value).expect("a JSON value always serializes"))
}

/// Writes one access unit as a UNIT and its UNIT_DATA. A unit over the limit is an error.
pub fn write_unit(w: &mut impl Write, seq: u64, pts: u64, keyframe: bool, data: &[u8]) -> Result<()> {
    if data.len() > MAX_UNIT {
        bail!("an access unit of {} bytes", data.len());
    }
    let first = data.len().min(MAX_FRAME_PAYLOAD - UNIT_HEADER);
    let mut out = Vec::with_capacity(5 + UNIT_HEADER + first);
    out.push(UNIT);
    out.extend_from_slice(&((UNIT_HEADER + first) as u32).to_be_bytes());
    out.extend_from_slice(&seq.to_be_bytes());
    out.extend_from_slice(&pts.to_be_bytes());
    out.push(if keyframe { UNIT_KEYFRAME } else { 0 });
    out.extend_from_slice(&(data.len() as u32).to_be_bytes());
    out.extend_from_slice(&data[..first]);
    w.write_all(&out)?;
    for chunk in data[first..].chunks(MAX_FRAME_PAYLOAD - 8) {
        let mut head = Vec::with_capacity(13);
        head.push(UNIT_DATA);
        head.extend_from_slice(&((8 + chunk.len()) as u32).to_be_bytes());
        head.extend_from_slice(&seq.to_be_bytes());
        w.write_all(&head)?;
        w.write_all(chunk)?;
    }
    Ok(())
}

/// The next frame, or None at the end of the stream between frames.
pub fn read_frame(r: &mut impl Read) -> Result<Option<(u8, Vec<u8>)>> {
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
    if len > MAX_FRAME_PAYLOAD {
        bail!("a frame of {len} bytes");
    }
    let mut payload = vec![0; len];
    r.read_exact(&mut payload)?;
    Ok(Some((head[0], payload)))
}

#[derive(Debug, PartialEq)]
pub enum Input {
    Motion { x: f32, y: f32 },
    Button { x: f32, y: f32, button: u32, pressed: bool },
    Axis { x: f32, y: f32, source: u8, stop: u8, dx: f32, dy: f32, v120x: i32, v120y: i32 },
    Key { key: u32, pressed: bool },
    Modifiers(u8),
}

/// A TOUCH_* frame's content. `id` is the app's, for as long as the point is down.
#[derive(Debug, PartialEq, Clone, Copy)]
pub enum TouchEvent {
    Down { id: u32, x: f32, y: f32 },
    Motion { id: u32, x: f32, y: f32 },
    Up { id: u32 },
    Cancel,
    Frame,
}

/// An `ime`, whose fields docs/gui-protocol.md defines.
#[derive(Deserialize, Debug, PartialEq, Default)]
#[serde(default, rename_all = "camelCase")]
pub struct Ime {
    pub session: u32,
    pub serial: u32,
    pub delete_before: u32,
    pub delete_after: u32,
    pub commit: String,
    pub preedit: String,
    pub preedit_cursor_begin: Option<i32>,
    pub preedit_cursor_end: Option<i32>,
}

#[derive(Debug, PartialEq)]
pub enum Incoming {
    Keyframe,
    Presented(u64),
    Input(Input),
    Touch(TouchEvent),
    Output {
        width: u32,
        height: u32,
        scale: f64,
    },
    Layout {
        layout: String,
        variant: String,
    },
    Text(String),
    Ime(Ime),
    Close,
    /// What a receiver skips: unknown types, reserved ones, and another window's input.
    Skipped,
}

struct Fields<'a>(&'a [u8]);

impl Fields<'_> {
    fn take<const N: usize>(&mut self) -> Result<[u8; N]> {
        let Some((head, rest)) = self.0.split_first_chunk::<N>() else {
            bail!("a frame too short for its fields");
        };
        self.0 = rest;
        Ok(*head)
    }
    fn u8(&mut self) -> Result<u8> {
        Ok(self.take::<1>()?[0])
    }
    fn u32(&mut self) -> Result<u32> {
        Ok(u32::from_be_bytes(self.take()?))
    }
    fn i32(&mut self) -> Result<i32> {
        Ok(i32::from_be_bytes(self.take()?))
    }
    fn u64(&mut self) -> Result<u64> {
        Ok(u64::from_be_bytes(self.take()?))
    }
    fn f32(&mut self) -> Result<f32> {
        Ok(f32::from_be_bytes(self.take()?))
    }
}

/// What a frame from the app says. An error is a violation, which ends the stream.
pub fn parse(ty: u8, payload: &[u8]) -> Result<Incoming> {
    let mut f = Fields(payload);
    Ok(match ty {
        JSON => return parse_json(payload),
        KEYFRAME => Incoming::Keyframe,
        PRESENTED_UNIT => Incoming::Presented(f.u64()?),
        TOUCH_DOWN | TOUCH_UP | TOUCH_MOTION | TOUCH_CANCEL | TOUCH_FRAME => {
            let window = f.u32()?;
            let event = parse_touch(ty, &mut f)?;
            if window == WINDOW { Incoming::Touch(event) } else { Incoming::Skipped }
        }
        POINTER_MOTION | POINTER_BUTTON | POINTER_AXIS | POINTER_LEAVE | KEY | MODIFIERS => {
            let window = f.u32()?;
            let input = parse_input(ty, &mut f)?;
            match input {
                Some(input) if window == WINDOW => Incoming::Input(input),
                _ => Incoming::Skipped,
            }
        }
        _ => Incoming::Skipped,
    })
}

fn parse_touch(ty: u8, f: &mut Fields) -> Result<TouchEvent> {
    Ok(match ty {
        TOUCH_DOWN => TouchEvent::Down { id: f.u32()?, x: f.f32()?, y: f.f32()? },
        TOUCH_MOTION => TouchEvent::Motion { id: f.u32()?, x: f.f32()?, y: f.f32()? },
        TOUCH_UP => TouchEvent::Up { id: f.u32()? },
        TOUCH_CANCEL => TouchEvent::Cancel,
        _ => TouchEvent::Frame,
    })
}

/// A frame's input, or None for one that reaches nothing: POINTER_LEAVE, as the virtual pointer has
/// nowhere to leave to.
fn parse_input(ty: u8, f: &mut Fields) -> Result<Option<Input>> {
    Ok(Some(match ty {
        POINTER_MOTION => Input::Motion { x: f.f32()?, y: f.f32()? },
        POINTER_BUTTON => Input::Button { x: f.f32()?, y: f.f32()?, button: f.u32()?, pressed: f.u8()? != 0 },
        POINTER_AXIS => Input::Axis {
            x: f.f32()?,
            y: f.f32()?,
            source: f.u8()?,
            stop: f.u8()?,
            dx: f.f32()?,
            dy: f.f32()?,
            v120x: f.i32()?,
            v120y: f.i32()?,
        },
        KEY => Input::Key { key: f.u32()?, pressed: f.u8()? != 0 },
        MODIFIERS => Input::Modifiers(f.u8()?),
        _ => return Ok(None),
    }))
}

fn parse_json(payload: &[u8]) -> Result<Incoming> {
    #[derive(Deserialize, Default)]
    #[serde(default)]
    struct Output {
        width: u32,
        height: u32,
        scale: f64,
    }
    #[derive(Deserialize, Default)]
    #[serde(default)]
    struct Layout {
        layout: String,
        variant: String,
    }
    #[derive(Deserialize, Default)]
    #[serde(default)]
    struct Text {
        window: u32,
        text: String,
    }
    let msg: Value = serde_json::from_slice(payload).context("a JSON frame that isn't JSON")?;
    let Some(kind) = msg.get("type").and_then(Value::as_str).map(str::to_owned) else {
        bail!("a JSON frame with no type");
    };
    Ok(match kind.as_str() {
        "output" => {
            let o: Output = serde_json::from_value(msg).context("a malformed output")?;
            Incoming::Output { width: o.width, height: o.height, scale: o.scale }
        }
        "keyboard-layout" => {
            let l: Layout = serde_json::from_value(msg).context("a malformed keyboard-layout")?;
            Incoming::Layout { layout: l.layout, variant: l.variant }
        }
        "text" => {
            let t: Text = serde_json::from_value(msg).context("a malformed text")?;
            if t.window == WINDOW { Incoming::Text(t.text) } else { Incoming::Skipped }
        }
        "ime" => Incoming::Ime(serde_json::from_value(msg).context("a malformed ime")?),
        "close" => Incoming::Close,
        _ => Incoming::Skipped,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn input(ty: u8, rest: &[u8]) -> Result<Incoming> {
        let mut p = 1u32.to_be_bytes().to_vec();
        p.extend_from_slice(rest);
        parse(ty, &p)
    }

    #[test]
    fn a_unit_over_a_frame_splits_with_its_seq() {
        let data = vec![7u8; MAX_FRAME_PAYLOAD * 2 + 5];
        let mut out = Vec::new();
        write_unit(&mut out, 9, 1234, true, &data).unwrap();
        let mut r = out.as_slice();
        let (ty, first) = read_frame(&mut r).unwrap().unwrap();
        assert_eq!(ty, UNIT);
        assert_eq!(first[..8], 9u64.to_be_bytes());
        assert_eq!(first[8..16], 1234u64.to_be_bytes());
        assert_eq!(first[16], 1);
        assert_eq!(first[17..21], (data.len() as u32).to_be_bytes());
        let mut total = first.len() - UNIT_HEADER;
        while let Some((ty, rest)) = read_frame(&mut r).unwrap() {
            assert_eq!(ty, UNIT_DATA);
            assert_eq!(rest[..8], 9u64.to_be_bytes());
            total += rest.len() - 8;
        }
        assert_eq!(total, data.len());
    }

    #[test]
    fn a_unit_over_the_limit_is_refused() {
        assert!(write_unit(&mut Vec::new(), 1, 0, false, &vec![0; MAX_UNIT + 1]).is_err());
    }

    #[test]
    fn a_receiver_skips_what_it_does_not_know() {
        assert_eq!(parse(0x7f, b"anything").unwrap(), Incoming::Skipped);
        assert_eq!(parse(JSON, br#"{"type":"future","x":1}"#).unwrap(), Incoming::Skipped);
    }

    #[test]
    fn trailing_bytes_after_fixed_fields_are_ignored() {
        let mut p = 5u64.to_be_bytes().to_vec();
        p.push(0xff);
        assert_eq!(parse(PRESENTED_UNIT, &p).unwrap(), Incoming::Presented(5));
        let mut key = 30u32.to_be_bytes().to_vec();
        key.extend_from_slice(&[1, 9, 9]);
        assert_eq!(input(KEY, &key).unwrap(), Incoming::Input(Input::Key { key: 30, pressed: true }));
    }

    #[test]
    fn a_short_frame_and_broken_json_are_violations() {
        assert!(parse(PRESENTED_UNIT, &[0; 7]).is_err());
        assert!(input(KEY, &[0; 2]).is_err());
        assert!(parse(JSON, b"{not json").is_err());
        assert!(parse(JSON, b"{}").is_err());
    }

    #[test]
    fn another_window_is_skipped() {
        let mut p = 2u32.to_be_bytes().to_vec();
        p.extend_from_slice(&30u32.to_be_bytes());
        p.push(1);
        assert_eq!(parse(KEY, &p).unwrap(), Incoming::Skipped);
        assert_eq!(parse(TOUCH_FRAME, &2u32.to_be_bytes()).unwrap(), Incoming::Skipped);
        assert_eq!(parse(JSON, br#"{"type":"text","window":2,"text":"x"}"#).unwrap(), Incoming::Skipped);
    }

    #[test]
    fn touch_frames_are_parsed_into_touch_events() {
        let mut at = 7u32.to_be_bytes().to_vec();
        at.extend_from_slice(&12.5f32.to_be_bytes());
        at.extend_from_slice(&40.0f32.to_be_bytes());
        let touch = Incoming::Touch;
        assert_eq!(input(TOUCH_DOWN, &at).unwrap(), touch(TouchEvent::Down { id: 7, x: 12.5, y: 40.0 }));
        assert_eq!(input(TOUCH_MOTION, &at).unwrap(), touch(TouchEvent::Motion { id: 7, x: 12.5, y: 40.0 }));
        assert_eq!(input(TOUCH_UP, &7u32.to_be_bytes()).unwrap(), touch(TouchEvent::Up { id: 7 }));
        assert_eq!(input(TOUCH_CANCEL, &[]).unwrap(), touch(TouchEvent::Cancel));
        assert_eq!(input(TOUCH_FRAME, &[]).unwrap(), touch(TouchEvent::Frame));
        assert!(input(TOUCH_DOWN, &7u32.to_be_bytes()).is_err());
    }

    #[test]
    fn the_answer_says_touch_only_when_there_is_some() {
        let said = |touch| serde_json::from_slice::<Value>(&answer_line(1, 640, 480, 1.0, "i", touch)).unwrap();
        assert_eq!(said(true)["touch"], json!(true));
        assert!(said(false).get("touch").is_none());
    }

    #[test]
    fn sizes_round_down_to_even() {
        assert_eq!(even_size(505, 1123), Some((504, 1122)));
        assert_eq!(even_size(1, 100), None);
        assert_eq!(even_size(16384, 16384), None);
    }
}
