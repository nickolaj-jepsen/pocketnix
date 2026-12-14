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

## Traps in libghostty-vt (verified on the desktop, vt-1.1.0)

- `ghostty_shim.c` is all that uses its C API; a bump of the `ghostty` input
  takes `checks.ghostty-fuzz` and the contract test. The `_get` and `_set` calls
  take `void *`, so a value whose type changed between versions still compiles:
  check each data and option kind the shim passes against the new header.
- `CONTINUATION_MAX_BYTES` has to be set before any input, or a snapshot taken
  inside a sequence fails. The formatter and grid refs read only the active
  screen, so `Screen.MAIN` under the alternate reads a snapshot's copy.
- A new terminal keeps about 10 KB of scrollback whatever
  `SCROLLBACK_MAX_LINES` says, until `SCROLLBACK_MAX_BYTES` is raised too.
- New default colours keep a program's overrides, and a full reset keeps its
  foreground, background and cursor: only OSC 104/110/111/112 drop them, which
  must wait for the stream's ground or they cut a half-written sequence.
- The Kitty image media, off by default, read files or shared memory the guest
  names: keep them off.
- `checks.ghostty-fuzz` doesn't fuzz under ASan, whose shadow memory grows about
  a quarter MiB per terminal until it passes any limit; ASan reads the corpus once.
- A render state's default colours stay white on black until both foreground and
  background are set, and reverse video swaps them there; `pn_render` swaps them back, as
  `GhosttyRenderer` swaps each cell's.
- A selection read from the terminal is only good until the next mutating call; one
  set on it is the terminal's, and follows its text as that scrolls.
- The render state doesn't honour mode 2026 by itself: capture the frame in
  `OPT_RENDER_HOLD`'s callback, skip updates during the hold, and time the hold out,
  or a program that never ends one freezes the screen.

## Settled for the ghostty engine

- It follows desktop Ghostty's default settings where the two engines differ, so these
  are intended, not bugs: the menu's Reset terminal clears the text, as Ghostty's reset
  does (Termux keeps it), the cursor blinks, and bold doesn't brighten a colour.

## Traps in the ghostty view (verified on an API 36 emulator)

- `ACTION_CANCEL` follows an injected touch whose first event has an unknown tool type:
  Compose's pointer interop cancels it. A script's pinch has to start as a `FINGER`.
