# Traps in `:feature-gui`

The repository's root `AGENTS.md` has the working rules and the traps
that cross directories.

## Traps (read from the sources)

- `GuiReader` throws on a COMMIT encoding it doesn't know, which ends the GUI
  link, and the compositor's `HelloMsg` ignores hello fields it doesn't know. So
  a new encoding is offered in the app's hello, and sent only when offered.
- A video unit's `seq` travels through the decoder as its presentation time, and
  comes back as the image's timestamp: that's how `VideoPipeline` answers for it.
  So a new stream needs a new decoder, as timestamps must keep rising.
- The video layer's dataspace has sRGB's transfer, not SMPTE 170M's, though the
  SPS says 170M: the bridge converts sRGB pixels with a matrix alone, and with
  170M the compositor converts the transfer too, which lifts mid-greys. Checked
  by sampling a screenshot of known colours.
- `GuiSession`'s app constructor asks `GuiNative` for the unpacker at the first
  commit, and `GuiNative` loads a native library a JVM test doesn't have. A JVM
  test that sends commits through a `GuiSession` passes its own `unpacker`
  (the tests' `JavaUnpacker`).
