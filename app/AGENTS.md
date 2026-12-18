# Traps in the app

The repository's root `AGENTS.md` has the working rules and the traps
that cross directories; `engine-avf/AGENTS.md` the ones around the VM and AVF.

## Traps (verified on the desktop)

- Android creates content providers before `Application.onCreate`: anything the
  provision provider reaches must not depend on onCreate having run.
- An unsigned release build must have no `release` signing config at all;
  `build.gradle.kts` only makes one when a keystore is given.
- Any uncaught exception on an app thread kills the process, and so a VM it started;
  `PocketnixApp` logs worker-thread ones instead, and guest output goes
  through a fuzzed emulator (`FuzzTest`).
