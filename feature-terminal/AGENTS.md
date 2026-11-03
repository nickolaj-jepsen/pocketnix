# Traps in `:feature-terminal`

The repository's root `AGENTS.md` has the working rules and the traps
that cross directories.

## Traps (verified on a Pixel 8 Pro, GrapheneOS, Android 17)

- Termux's `ByteQueue` throws on a zero-length write; keep empty writes out.

## Traps (verified on the desktop)

- Only `terminal/termux/` may use the vendored `com.termux` types; everything
  else goes through `TerminalModel` and `TerminalSurface`, and may name an engine
  only to choose it, as `Tabs`' default does. The vendored modules aren't on
  `:app`'s compile classpath, and a test drains a Termux tab through
  `TermuxModel.drainOutput`.

## Traps in libghostty-vt (verified on the desktop, v1.4.0)

- Its C API is marked unstable, and `ghostty_shim.c` is all that uses it; a bump
  of the `ghostty` input takes `checks.ghostty-fuzz` and the contract test.
- `CONTINUATION_MAX_BYTES` has to be set before any input, or a snapshot taken
  inside a sequence fails. The formatter and grid refs read only the active
  screen, so `Screen.MAIN` under the alternate reads a snapshot's copy.
- A new terminal keeps about 10 KB of scrollback whatever
  `SCROLLBACK_MAX_LINES` says, until `SCROLLBACK_MAX_BYTES` is raised too.
- New default colours keep a program's overrides, and a full reset keeps its
  foreground, background and cursor: only OSC 104/110/111/112 drop them, which
  must wait for the stream's ground or they cut a half-written sequence.
- The Kitty image media read files or shared memory the guest names: stay off.
- `checks.ghostty-fuzz` doesn't fuzz under ASan, whose shadow memory grows about
  a quarter MiB per terminal until it passes any limit; ASan reads the corpus once.
