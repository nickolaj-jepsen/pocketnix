# Traps in the video bridge

The repository's root `AGENTS.md` has the working rules and the traps
that cross directories.

It is a C ABI over x264 and libyuv (`shim/encoder.c`), so x264's versioned symbols and
`x264_param_t`'s layout stay its header's. The check is `checks.x86_64-linux.video`; `cargo test`
needs `x264`, `libyuv` and `libxkbcommon` in its environment.

`pocketnix-video-encoder` shares the encoder with the compositor's per-window video, which can't
link it (`compositor/AGENTS.md`); `checks.x86_64-linux.compositor` is the check that runs it.

## Traps (verified on the desktop)

- wlroots drops an input-method commit whose serial isn't the count of `done`s it sent, and
  resets the pending edit with it. A client's commit can cross ours, so each `ime` is followed by
  a sync: a `done` before the sync's answer means it went nowhere, and it goes again.
- foot ignores a text-input `done` that's behind its own commits, and commits after every redraw.
  That loses an edit sent right after another whichever serial the bridge uses: it is what
  docs/gui-protocol.md's `ime` section tells the app to allow for.
- wlroots' image capture waits for damage on every `capture` but a session's first. A unit that
  must come whether or not anything changed comes from a new session.
- With no other device, a seat gains a capability only when a virtual device appears, and a client
  needs a round trip to use it: events before that are lost. Destroying the last device takes the
  capability and the focus. The devices go up once, before the answer to the first Hello and
  before the default config's clients.
- sway's `swaybar_command` runs one program, with sway's arguments after it: a line with
  arguments of its own fails with no message but the bar's absence.
- In a test, a client's stdout is a pipe: `wev` holds its lines back without `stdbuf -oL`.
- `systemctl --user mask --runtime` doesn't mask a NixOS unit, as `/etc/systemd/user` comes first.
  A test that needs a unit to fail gives it a drop-in under `$XDG_RUNTIME_DIR/systemd/user`.
