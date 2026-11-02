# Traps in `:feature-terminal`

The repository's root `AGENTS.md` has the working rules and the traps
that cross directories.

## Traps (verified on a Pixel 8 Pro, GrapheneOS, Android 17)

- Termux's `ByteQueue` throws on a zero-length write; keep empty writes out.
