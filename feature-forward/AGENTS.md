# Traps in `:feature-forward`

The repository's root `AGENTS.md` has the working rules and the traps
that cross directories.

## Traps (verified on a Pixel 8 Pro, GrapheneOS, Android 17)

- Forwards share the phone's ports with other apps: another app holding
  `[::]:<port>` makes ours fail to listen, and `adb forward` reaches theirs.
