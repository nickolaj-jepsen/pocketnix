# Traps in the app

The repository's root `AGENTS.md` has the working rules and the traps
that cross directories; `engine-avf/AGENTS.md` the ones around the VM and AVF.

## Traps (verified on a Pixel 8 Pro, GrapheneOS, Android 17)

- Forwards share the phone's ports with other apps: another app holding
  `[::]:<port>` makes ours fail to listen, and `adb forward` reaches theirs.

## Traps (verified on the desktop)

- Android creates content providers before `Application.onCreate`: anything the
  provision provider reaches must not depend on onCreate having run.
- An unsigned release build must have no `release` signing config at all;
  `build.gradle.kts` only makes one when a keystore is given.
- Any uncaught exception on an app thread kills the process and so the VM;
  `PocketnixApp` logs worker-thread ones instead, and guest output goes
  through a fuzzed emulator (`FuzzTest`).
- "The default network is validated" overreports: a VPN that never goes away
  (Tailscale) stays the app's validated default network with no underlying
  link (`UnderlyingNetworks: []`), so with Wi-Fi and mobile data off
  `host-state` keeps saying online (and metered, from the last network) and
  `pocketnix-online.target` stays active until the VPN app is stopped. The
  VM's own `avf_tap_fixed` is a validated ethernet network without INTERNET
  too.
