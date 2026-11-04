# Traps in the compositor

The repository's root `AGENTS.md` has the working rules and the traps
that cross directories.

## Traps (verified on the desktop)

- `systemd-run --user` finds the user manager through `XDG_RUNTIME_DIR`
  (`DBUS_SESSION_BUS_ADDRESS` alone isn't enough): a desktop compositor
  started with a private runtime dir can't launch anything ("Failed to
  connect to user scope bus via local transport").

## Licensing

This crate is Apache-2.0, and CI's aarch64 job pushes its binary to the public cache with no source
beside it. x264 is GPL, so linking it would change what publishing this binary means. Per-window
video stays behind `VideoEncoder` for that reason: the encoder is `video/`'s GPL
`pocketnix-video-encoder`, a separate program this one starts when `--video-encoder` names it.
`checks.<system>.compositor` only takes that program and ffmpeg on x86_64 (`withVideoTests`), as the
aarch64 job would publish what they build too.
