# Traps in `:feature-terminal`

The repository's root `AGENTS.md` has the working rules and the traps
that cross directories.

## Traps (verified on a Pixel 8 Pro, GrapheneOS, Android 17)

- Termux's `ByteQueue` throws on a zero-length write; keep empty writes out.

## Traps (verified on the desktop)

- Only `terminal/termux/` may name a Termux type; everything else goes through
  `TerminalModel` and `TerminalSurface`. The vendored modules aren't on `:app`'s
  compile classpath, and a test drains a Termux tab through `TermuxModel.drainOutput`.
