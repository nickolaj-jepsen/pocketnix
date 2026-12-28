# pocketnix

Run NixOS on an Android phone as a real virtual machine, without root.

pocketnix gives you a terminal into a NixOS guest on your phone. The app can
set the guest up for you, or you can build it from your own flake. It runs under
the Android Virtualization Framework (AVF) where supported, or more slowly
under QEMU. You can also use the app to connect to another Linux machine.

- An Android app that runs the VM in the background, with terminals side by side in a strip,
  extra keys, a command palette and a Quick Settings tile.
- A NixOS module that builds the bootable image and the guest agent.
- A CLI that provisions a phone over adb and injects secrets into the image.
- Integration with Android: notifications, `xdg-open`, the clipboard, the share
  sheet, the Files app, shared Android folders, and port forwards.
- Setup from the app: it downloads a NixOS image and configures it (user,
  services, packages), no Nix knowledge needed. Or provision your own flake.
- Updates and rollbacks from the app. Your own flake's updates arrive built.
- Optional Wayland apps, beside the terminals or in Android windows of their own.
- An optional [sandbox](docs/configuration.md#sandbox) for agents and other commands: review what
  one changed in a project before it reaches your files.

> [!WARNING]
> Early work. Check the [reported device outcomes](docs/getting-started.md#tested-devices).
> Uninstalling the app deletes the VM's disk. [Back up your guest's files first](docs/recovery.md).

## Quick start

- **Run Linux on this phone:** [Install the app and set up a guest](docs/getting-started.md#run-linux-on-this-phone).
  For AVF you need a computer with adb once. Emulation needs no computer. Neither route needs Nix.
- **Bring my own NixOS flake:** [Start from the guest template](docs/getting-started.md#1-describe-the-guest),
  then provision over adb. You'll need an AVF-capable phone and a computer with Nix that can build for `aarch64-linux`.
- **Connect to a Linux machine:** [Run the remote agent](docs/getting-started.md#a-remote-machine) on a machine
  with Nix that you can reach over SSH, then add it in the Android app. No AVF or adb needed.

## Docs

- [Getting started](docs/getting-started.md): requirements, first install, first boot
- [Configuration](docs/configuration.md): the module, by topic
- [Options](docs/options.md): every module option, generated from the modules
- [Updates](docs/updates.md): build host, published path, rollback, boot recovery
- [Backup and restore](docs/recovery.md): move your guest files to a fresh guest
- [Move a task](docs/task-move.md) (experimental): a worktree and its Claude Code conversation, to another machine and back
- [Desktop apps](docs/gui.md): the main screen, and Wayland apps beside the terminals
- [Architecture](docs/architecture.md): how the pieces fit, and why
- [Development](docs/development.md): building, testing, releasing
- [GUI protocol](docs/gui-protocol.md): the compositor-to-app wire format
- [Video protocol](docs/video-protocol.md): the whole-desktop backend's wire format

## License

GPL-3.0-or-later. The terminal libraries come from [Termux](https://github.com/termux/termux-app),
under GPL-3.0-only with Apache-2.0 parts from Terminal Emulator for Android, so the APK as a whole is
conveyed under GPLv3 while they're in it.
The guest compositor (`compositor/`) started from
[wprs](https://github.com/wayland-transpositor/wprs) and stays Apache-2.0
(see `compositor/LICENSE` and `compositor/NOTICE`). The app's zstd decoder
(`feature-gui/src/main/cpp/zstd`) is [Zstandard](https://github.com/facebook/zstd)'s,
under its BSD licence. The ghostty terminal engine is [libghostty-vt](https://github.com/ghostty-org/ghostty)
(MIT) and the projects it vendors, whose licences are in `third-party/project.tsv` and the app's About.

Earlier releases (`v0.1.0`'s README says so) carried parts of the AVF engine ported from
[Podroid](https://github.com/ExTV/Podroid), under GPL-2.0-or-later. The tree no longer holds
that code (git history: "remove what came from Podroid"), and `docs/development.md`'s
[Provenance](docs/development.md#provenance) says where the third-party source that remains comes from.

The APK also carries a modified [QEMU](https://www.qemu.org) (GPL-2.0-only, as its
own program that the app runs) and the libraries inside it. About's Licences lists
everything the APK carries with its licence text, and QEMU's source is published
beside each release's APK as `pocketnix-qemu-source-<version>.tar.gz`
([Releasing](docs/development.md#releasing)).
