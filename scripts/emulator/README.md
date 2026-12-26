# Emulator runs of the remote UI and the video desktop

`run.sh` drives the real UI on an Android emulator against a throwaway sshd and
`nix run .#remote-agent`: `docs/development.md`, "The remote UI on an emulator".
`run.sh -h` lists its arguments. They run as this user on high loopback ports, with
keys of their own under the state directory, and never touch `~/.ssh` or a phone.

## The video harness

`video.sh` runs this checkout's debug app on an x86_64 emulator, over TCP to a desktop
NixOS VM (`video-guest.nix`) with this checkout's agent, compositor, video bridge and sway, both
GUI backends and per-window video, `wev` and `pocketnix-gui-bench`. It builds the APK
(`assembleDebug`, or takes `--apk`) and the guest; Nix sees only files git tracks, so `git add`
new ones. `video.sh -h` lists its arguments; its ports are the `console_port` line's variables.

- `video.sh`: opens the Desktop, taps a `wev` window there and prints PASS or FAIL, the
  decoded frames and `wev`'s press. PASS proves a `wl_touch` down reached `wev`: touch is the app's
  default input mode when the guest has a touchscreen, so a pointer press alone fails the run.
- `video.sh -- <command>…` or `--keep`: brings it all up, sets `--knob <id>=<value>`s and opens
  the Desktop (`--no-desktop` leaves `gui.backend` as it is), then runs the command, or holds
  until signalled. Its environment is `$POCKETNIX_HARNESS_STATE/env.sh`: `adb` on the
  emulator's own server, `pocketnix` (`control`, `bench --ssh "$POCKETNIX_HARNESS_SSH"`),
  and `guest`, `guest-root`, `guest-client` and `guest-journal` for the guest, whose own
  comments say how to use them. `guest-client` names its unit afresh each run: a reused name
  replays the old unit's journal.
- `video.sh --no-desktop -- scripts/emulator/monitor.sh`: a `wev` window on a monitor, which is one of
  Android's overlay displays, with the launcher and bars Android puts on one. It checks the window's
  room there with Android's bars hidden and shown, its page as the trackpad and soft keyboard, that
  a hardware keyboard's keys reach it from both sides and after All Apps or the notification shade
  had them, another page and Home in front, and each way there and back: the menu, Ctrl+Alt+M, the
  banner, a short unplugging and one for good.
  Run it with `--api` 36, 37.0 and 37.2, as the monitor's bars differ: on 36 they hide only while the
  monitor has the keys and there's no status bar to open the shade from, and before 37.2 no taskbar
  stays to open All Apps from. It prints `SKIP` for those steps.
  An overlay has no refresh rate to choose, and its clicks are injected, so real monitors, bars that a
  mouse at the edge brings in and frame pacing are left to a phone.

One run at a time holds `$XDG_RUNTIME_DIR/pocketnix-video-harness.lock` (`video.sh` exits when `XDG_RUNTIME_DIR` is unset); another waits, says so
and has no timeout, and touches nothing in the state directory until it has the lock. `--keep`
holds the lock until it is signalled. The emulator runs with its own `TMPDIR`, where `netsimd`
writes the `netsim.ini` that emulators find it by, so no other emulator attaches to the run's
`netsimd`. Every exit stops the emulator, the VM and everything else carrying the run's
`POCKETNIX_HARNESS_RUN` (`netsimd` included), and deletes the AVD and the VM's disk; logs stay
in `build/video-harness/logs` (`--state` moves it, to a path without whitespace). A step that
fails once `wev` is started adds what each layer saw of the tap (`evidence` in `video.sh`), and
the next run moves the logs of a run that didn't pass to `logs.failed`, where one such run stays
through the passes after it. An emulator that dies mid-run (`bad_function_call`) is no result:
run it again.
