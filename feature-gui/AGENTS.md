# Traps in `:feature-gui`

The repository's root `AGENTS.md` has the working rules and the traps
that cross directories.

## Traps (read from the sources)

- `GuiReader` throws on a COMMIT encoding it doesn't know, which ends the GUI
  link, and the compositor's `HelloMsg` ignores hello fields it doesn't know. So
  a new encoding is offered in the app's hello, and sent only when offered.
