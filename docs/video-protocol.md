# Video protocol

The whole-desktop GUI backend: a headless desktop in the guest, encoded to
H.264, on a `video` stream from the app. [The GUI protocol](gui-protocol.md) is
the other backend, and this page reuses its input messages. Code matches this page.

This page is version 1 of the `video` feature, the number the agent's Hello
reports under `features` and the app's under its own. The Hello's `version` is the
agent protocol's, as on every stream.

## Transport

- The app opens an agent connection whose Hello names stream `video`
  (`protocol.StreamVideo`). The agent hands it to the guest's video bridge, as
  out-of-process stream kinds go ([The agent link](architecture.md#the-agent-link)),
  and the bridge answers the Hello. The answer is one JSON line, at the `version`
  the bridge received, and there's no second Hello in frames.
- The bridge's socket admits only root and its own uid, by peer credentials.
- After the answer, both directions carry frames framed like the GUI protocol's:
  `[type u8][length u32 BE][payload]`, payload at most `MaxFramePayload` (1 MiB),
  integers big-endian and `f32` an IEEE 754 single, big-endian.
- Type `0x00` is JSON, one UTF-8 object with a `"type"` string and camelCase
  fields. Every other type is binary.
- A receiver skips frame types it doesn't know, and ignores unknown JSON `type`s
  and unknown fields, and trailing bytes after the fixed fields of KEYFRAME,
  PRESENTED and input. A type number or message name never changes meaning, and an
  incompatible change bumps the feature's version.
- Any other violation is fatal: the receiver closes the stream, and the app opens
  a new one, which costs a keyframe.

| type | name | direction |
|---|---|---|
| `0x00` | JSON | both |
| `0x20`–`0x24`, `0x30`, `0x31`, `0x40`–`0x44` | [input](#input) | app → bridge |
| `0x50` | UNIT | bridge → app |
| `0x51` | UNIT_DATA | bridge → app |
| `0x52` | KEYFRAME | app → bridge |
| `0x53` | PRESENTED | app → bridge |

## Handshake

The app's Hello carries, beside the fields every Hello has:

| field | meaning |
|---|---|
| `width`, `height` | The size the app asks to have encoded, at most its view's in physical pixels, and even. A smaller size costs a phone far less, and the app scales the picture up. |
| `scale` | The desktop's scale: desktop pixels are `width / scale` by `height / scale`. |
| `codecs` | Codecs the app can decode, best first. Version 1 knows `"h264"`. |
| `maxBitrate` | Optional. The most the stream may average, in bit/s: a remote link is smaller than vsock. Absent or 0 means no cap. |

The bridge answers with a Hello carrying:

| field | meaning |
|---|---|
| `width`, `height` | The stream's size in pixels, which may differ from what was asked (see [Resizes](#resizes)). |
| `scale` | The scale in force. |
| `codec` | The codec chosen from `codecs`. |
| `touch` | True when TOUCH_* reach the desktop's clients. Absent means they don't, and the app uses Pointer or Trackpad mode. |
| `instance` | A random string fixed for the desktop's lifetime. A different one means its clients died. |

The bridge refuses with `{"type":"error","code":…,"message":…}` and closes when it
shares no codec with the app (`invalid`), or when the desktop can't start
(`unavailable`). The app doesn't redial after a refusal: it shows the message until
the user opens the desktop again. A stream the agent can't hand over gets the
agent's own error, as [The agent link](architecture.md#the-agent-link) has it.

The first UNIT after the answer is a keyframe, whether or not the desktop has
changed.

## Video

A UNIT is one H.264 access unit, Annex B, of one captured frame, split into frames
of this protocol as it needs:

| type | payload |
|---|---|
| UNIT `0x50` | `[seq u64][pts u64][flags u8][size u32][data]` |
| UNIT_DATA `0x51` | `[seq u64][data]` |

- `seq` counts units from 1 in a stream, with no gaps.
- `pts` is the frame's capture time in microseconds on the guest's monotonic clock.
- `flags` bit 0 says a keyframe: an IDR picture preceded by its SPS and PPS, so a
  decoder can start there.
- `size` is the access unit's whole length, at most 16 MiB. UNIT's `data` is its
  start, and UNIT_DATA frames carry the rest, in order and with nothing between
  them on the stream, until `size` bytes have arrived. More than `size`, a larger
  `size`, or another frame type before the end is a violation.
- There are no B-frames, so presentation order is decode order.
- The stream is 4:2:0, 8-bit, limited range, BT.601 (`smpte170m`), and says so in
  the SPS's VUI. The app shows it with this matrix and range, whatever the decoder
  assumes, and sRGB's transfer: the bridge converts a desktop's sRGB pixels with a
  matrix alone.
- The picture includes the cursor, and the app draws none, in any touch mode.
- Before a unit reaches a decoder, the app checks it, as for [the GUI protocol's video
  commits](gui-protocol.md#video-commits), with the bridge's Hello's or last `output`'s size,
  and a failure is a violation. A keyframe holds one SPS, one PPS and IDR slices, and any
  other unit holds no SPS, PPS or IDR slice.
- Units come when the desktop changes, and an idle desktop sends none: the app keeps
  showing the last picture. A stream's start, KEYFRAME and `output` each make a unit
  whether or not anything changed.

### Flow

The app sends PRESENTED `[seq u64]` once a unit has reached the display, or once it
has dropped it. A decoder that holds units gets them answered as they go in, for as
long as it holds them, or the limit below would stall it. A `seq` answers every
unit up to it. The bridge keeps at most 3 units unanswered, and while it's at that
limit it doesn't queue: it skips captures. When an answer lifts the limit and the
desktop changed since the last unit, a unit comes at once, showing the desktop as it
is by then. So a slow decoder or link costs frames, never latency.

While its view is hidden, the app stops answering, which stops the encoder. On
return it sends KEYFRAME, then PRESENTED for the last `seq` it received, so the unit
the answer lifts the limit for is the keyframe: a hidden app may have dropped its
references.

### Keyframes

KEYFRAME `[]` asks for a keyframe, when a decoder starts or fails. The next unit
encoded after it arrives is one, as soon as the flow limit allows, and requests
before that count as the one. The bridge makes keyframes only at the start of a
stream, after an `output`, and when asked, since one costs far more than a damaged
frame.

## Resizes

The app sends `{"type":"output","width":…,"height":…,"scale":…}` when its view
changes. The bridge changes the desktop's output and answers
`{"type":"output","width":…,"height":…,"scale":…}` with what is now in force, which
applies from the next unit, a keyframe, which comes as the flow limit allows, even
if nothing changed. Until that arrives, the app scales the picture it has and drops
positions it would send, since they'd land by the wrong size; a release still goes,
so nothing stays held. `width` and `height` are even, and the bridge rounds down. The
Hello's size doesn't bound them, as a view rotates.

## Input

The app sends the [GUI protocol's input](gui-protocol.md#input) frames, and their
rules hold, with these differences:

- There is one window: `[window u32]` is 1, and a frame naming another is ignored.
- Positions are in the stream's pixels, relative to its origin. The bridge divides
  them by `scale`.
- POINTER_RELATIVE stays reserved.
- POINTER_AXIS's `v120` reaches clients as whole steps, so the bridge keeps the
  remainder.
- TOUCH_* reach clients only when the answer's `touch` was true, and are otherwise
  ignored. TOUCH_CANCEL lifts every point, and a client may see that as an ordinary
  end of a touch rather than a cancel.
- `keyboard-layout` goes right after the answer, and when it changes.

`text` and `ime` JSON go as in the GUI protocol, and the bridge sends
[`text-input`](gui-protocol.md#text-input) as the compositor does, so the app knows
when a field wants a keyboard: `window` is 1, or 0 for none, and `cursorRect` may be
null. Without
an input method a guest's client offers none, and `text` still types.

An edit goes through the desktop's compositor, which ignores one that crosses a
change of the client's, so the bridge finds out whether an `ime` landed and sends it
again if not. All input after an `ime` waits for that and stays in the app's order. An
`ime` that keeps being crossed is given up in the end, and what waits when the stream
ends goes out before the release below.

An `ime` doesn't wait for the input before it, as only the desktop's compositor could ask
a client whether it has read that. So in a GTK client that is busy for a moment, a key and
the text after it can swap.

When the stream ends, the bridge releases every key, button and touch point the app
held.

The bridge's input reaches the desktop's clients alone, and its socket admits root
and its own uid, so another user in the guest can't inject input.

## Lifetime

The desktop starts when a `video` stream opens, not with the guest, and the app opens
one only when the user opens the desktop. It runs on a Wayland socket of its own
beside the compositor's, when both are installed. One stream at a time: a new one
replaces the old one, which ends.

- A stream that ends with no message leaves the desktop and its clients running, so
  a link that drops comes back to them, with the same `instance` and a keyframe. The
  app redials while the desktop is open, and until it's told otherwise.
- `{"type":"close"}` from the app ends the desktop and its clients, and then the
  stream. The app asks the user first, as ending it ends their apps, and with no
  stream up it opens one to send this. It doesn't redial until the user opens the
  desktop again.
- `{"type":"ended"}` from the bridge says the desktop ended by itself, such as a user
  leaving sway; the stream then ends, and the app doesn't redial.

Clipboard and sound don't cross this stream: they have their own, as they do for the
GUI protocol's windows.
