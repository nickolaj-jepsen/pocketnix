# Video protocol

The whole-desktop GUI backend: a headless desktop in the guest, encoded to
H.264, on a `video` stream from the app. [GUI apps](gui.md) has what a user sees
of the two backends; [the GUI protocol](gui-protocol.md) is the other one, and
this page reuses its input messages. Code matches this page.

A stream's version is the agent's `video` feature version
(`protocol.FeatureVideoVersion`), and this page is version 1.

## Transport

- The app opens an agent connection whose Hello names stream `video`
  (`protocol.StreamVideo`). The agent hands it to the guest's video bridge, as
  out-of-process stream kinds go ([The agent link](architecture.md#the-agent-link)),
  and the bridge answers the Hello.
- The bridge's socket admits only root and its own uid, by peer credentials.
- After the answer, both directions carry frames framed like the GUI protocol's:
  `[type u8][length u32 BE][payload]`, payload at most `MaxFramePayload` (1 MiB),
  integers big-endian and `f32` an IEEE 754 single, big-endian.
- Type `0x00` is JSON, one UTF-8 object with a `"type"` string and camelCase
  fields. Every other type is binary.
- A receiver skips frame types it doesn't know, and ignores unknown JSON `type`s,
  unknown fields and trailing bytes. A type number or message name never changes
  meaning, and an incompatible change bumps the feature's version.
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
| `width`, `height` | The view's size in physical pixels: what the app wants to show. |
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
(`unavailable`). A stream the agent can't hand over gets the agent's own error,
as [The agent link](architecture.md#the-agent-link) has it.

The first UNIT after the answer is a keyframe.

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
- `size` is the access unit's whole length. UNIT's `data` is its start, and
  UNIT_DATA frames carry the rest, in order and with nothing between them on the
  stream, until `size` bytes have arrived.
- There are no B-frames, so presentation order is decode order.
- The stream is 4:2:0, 8-bit, limited range, BT.709, and says so in the SPS's VUI.
- Units come when the desktop changes. An idle desktop sends nothing, and the app
  keeps showing the last picture.

### Flow

The app sends PRESENTED `[seq u64]` once a unit has reached the display, or once it
has dropped it. The bridge keeps at most 3 units unanswered, and
while it's at that limit it doesn't queue: it skips captures, and the next unit
shows the desktop as it is by then. So a slow decoder or link costs frames, never
latency. The app needn't answer each one: a `seq` answers every unit up to it.

### Keyframes

KEYFRAME `[]` asks for a keyframe, when a decoder starts or fails. The next unit is
one. Requests that arrive before it count as the one. The bridge makes keyframes
only at the start of a stream, after a resize, when asked, and at most every 10 s
otherwise, since one costs far more than a damaged frame.

## Resizes

The app sends `{"type":"output","width":…,"height":…,"scale":…}` when its view
changes. The bridge changes the desktop's output and answers
`{"type":"output","width":…,"height":…,"scale":…}` with what is now in force, which
applies from the next unit, a keyframe. Until that arrives, the app scales the
picture it has. A codec's limits may round the size: sizes are even.

## Input

The app sends the [GUI protocol's input](gui-protocol.md#input) frames, and their
rules hold, with these differences:

- There is one window: `[window u32]` is 1, and any other value is ignored.
- Positions are in the stream's pixels, relative to its origin. The bridge divides
  them by `scale`.
- POINTER_RELATIVE stays reserved.
- `text`, `ime` and `keyboard-layout` JSON go as in the [GUI protocol](gui-protocol.md).
- TOUCH_* reach clients only when the answer's `touch` was true, and are otherwise
  ignored.

When the stream ends, the bridge releases every key, button and touch point the app
held.

The bridge's input reaches clients of the desktop alone. It admits only the agent,
so another user in the guest can't inject input.

## Lifetime

The desktop starts when the first `video` stream opens, not with the guest, and runs
on a Wayland socket of its own beside the compositor's, when both are installed.
One stream at a time: a new one replaces the old one, which ends.

- A stream that ends with no message leaves the desktop and its clients running, so
  a link that drops comes back to them, with the same `instance` and a keyframe.
- `{"type":"close"}` ends the desktop and its clients, and then the stream.

Clipboard and sound don't cross this stream: they have their own, as they do for the
GUI protocol's windows.
