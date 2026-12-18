# Configuration

Two places hold configuration:

- The NixOS module (`pocketnix.guest.*`) owns what changes with the system.
  The agent sends it to the app on connect, and a `switch` applies it live.
- The app's Settings own what must be known before boot (the VM's hardware
  and network) and what only the phone can name (which Android folders to
  share). The exceptions are `pocketnix.guest.gpu.enable`, which asks for the
  GPU, and `pocketnix.guest.gui.enable`, which decides the kind of RAM ([Power](#power)):
  the VM's next start goes by them ([Design rules](architecture.md#design-rules)).

A guest the app sets up (`nixosModules.managed`) is configured from the app;
its `/etc/nixos/configuration.nix` takes the options below for anything
else ([A managed guest](updates.md#a-managed-guest)).

Every option, with its default and description, is in
[Options](options.md), generated from [`nix/module.nix`](../nix/module.nix).
This page shows them by topic.

## Terminal

```nix
pocketnix.guest = {
  user = "alice";
  terminal = {
    # Kinds of tab, in the "+" menu. Each runs `$SHELL -l [-c command]`.
    profiles = {
      shell = {};
      tmux.command = "tmux new-session -A -s main";
    };
    defaultProfile = "shell";

    # Pages of keys above the keyboard, in Termux's extra-keys names: swipe sideways
    # between pages, up on a key for its `popup`. ARROWS opens a pad of the arrow keys.
    extraKeys = [
      ["ESC" "CTRL" "ALT" "TAB" "ARROWS" {key = "/"; popup = "\\";}]
      ["HOME" "END" "PGUP" "PGDN" "F1" "F2" "F3"]
    ];

    # Termux color names: foreground, background, cursor, color0..color15.
    theme.colors = {background = "#1e1e2e"; foreground = "#cdd6f4";};
    theme.fontFamily = {package = pkgs.jetbrains-mono; family = "JetBrains Mono";};

    # The command palette lists these above the shell history.
    snippets."Follow the journal" = "journalctl -f";
  };
};
```

On the phone:

- Volume-down held is Ctrl, volume-up held is Termux's Fn (W/A/S/D arrows,
  1 to 0 for F1 to F10).
- The composer sends text through the phone keyboard with autocorrect and
  dictation, as a bracketed paste.
- A bell, OSC 9 or OSC 777 notification in a background tab badges it and
  posts an Android notification.
- A hyperlink a program printed (OSC 8, as `ls --hyperlink` prints) is
  underlined, and a tap on it opens it, unless the program reads the mouse;
  other taps bring up the keyboard. Only `http`, `https` and `file` links
  open, and a `file` link only when it's this guest's and under
  `files.root`. A `localhost` link whose port a forward maps elsewhere on
  the phone opens on that port.
- More… on a selection, or a mouse right-click, opens the terminal's menu:
  Open link… lists the links printed in the tab, hyperlinks or plain URLs,
  newest first; Share selection; Share transcript (the shell's scrollback,
  even from inside a full-screen program); and Reset terminal (modes and
  colours, not the screen).
- On the ghostty engine that menu and the command palette also offer
  Previous prompt and Next prompt, which scroll to the prompts a shell
  marked with OSC 133; without marks they do nothing.

## Port forwards

```nix
pocketnix.guest.forwards = {
  ssh = {guestPort = 22; hostPort = 2022;};
  web = {guestPort = 8080; lan = true;};          # every interface, not just 127.0.0.1
  mosh = {guestPort = 60001; protocol = "udp";};
};
```

- Forwards share the phone's ports with every other app. One that can't
  listen shows in the app and is retried.
- A UDP forward keeps one stream per phone-side client, dropped once idle.
- A TCP client's half-close doesn't reach the guest: one that ends its
  input and then waits for the reply, like `nc -N`, hangs. Browsers, HTTP
  clients and ssh are unaffected.
- A server you start in the guest, say `npm run dev`, is offered as a
  forward without editing the flake: the app asks in a notification
  (`pocketnix.guest.forwardOffers`). Only `pocketnix.guest.user`'s
  listeners are offered, and an allowed one is forgotten when the guest
  reboots. A server on `::1` alone is reached too.

## Graphical apps

```nix
pocketnix.guest.gui = {
  enable = true;
  backends = ["wayland" "video"];  # what to install; the default is wayland alone
};
```

`gui.backends` names the GUI backends the guest installs, and the agent
advertises them. Which one the app uses on a guest that offers both is the
app's `gui.backend` knob ([GUI apps](gui.md#full-desktops); the knobs are
`KnobRegistry`'s). Their descriptions in [Options](options.md) are the
source for what each does.

- `video`'s touch goes through `pocketnix-touch`, a system service that
  alone opens `/dev/uinput`: the session user can touch the desktop, but
  can't create input devices ([Security boundaries](architecture.md#security-boundaries)).
- `gui.perWindowVideo` lets the compositor send a busy window as H.264 to an
  app that decodes it (the app's `gui.videoEncoding` knob, debug builds). It
  is off by default, since the encoder links x264, which is GPL
  ([GUI protocol](gui-protocol.md#video-commits)).

## Android integration

All on by default.

| In the guest | On Android |
|---|---|
| `notify-send`, any libnotify program | notification, with actions |
| `xdg-open <url>`, `gio open` | opens in an Android app |
| `xdg-open <file>` (under `files.root`) | opens through the Files provider |
| `pocketnix-guest copy` / `paste`, OSC 52, Wayland apps (`gui.enable`) | the clipboard |
| `pocketnix-guest share <file>` | the share sheet |
| `pocketnix-guest pick` / `save`, the FileChooser portal | the document pickers |
| `files.root` | the Files app and every file picker |
| `share.directory` | where the share sheet drops files |

```nix
pocketnix.guest = {
  share.command = "notify-send shared"; # runs on each shared file, its path last
  files.root = "/home/alice/shared";
  integrations.xdgOpen = false;         # keep xdg-utils' own
};
```

From the background, Android won't let an app open an activity, so `open` and
`share` become a notification to tap.

## Shared Android folders

Pick folders in the app's settings. They mount in the guest under
`hostFolders.mountPoint`.

- Only the user can enter them, not even root.
- While the app is gone, operations fail with EIO and the mount stays.
- No symlinks; permission and owner changes are accepted and ignored.

## Phone state

The app tells the guest about the phone:

- systemd targets that are active while each holds:
  `pocketnix-online.target`, `pocketnix-unmetered.target`,
  `pocketnix-charging.target`, `pocketnix-power-save.target`. Bind units to them:

  ```nix
  systemd.services.backup = {
    bindsTo = ["pocketnix-unmetered.target" "pocketnix-charging.target"];
    after = ["pocketnix-unmetered.target" "pocketnix-charging.target"];
  };
  ```

- `pocketnix-guest host` and `/run/pocketnix/host.json` show the same state.
- The timezone follows the phone's while `time.timeZone` is null
  (`host.timeZone`).
- Without the app connected, the guest counts as offline and on battery.

## Storage

- The disk image is a sparse file as large as the phone's storage: it
  takes only what the guest has written. It grows that large at the boot
  after the guest's agent first says it has the storage balloon (below);
  a guest whose pocketnix predates the balloon gets only what the phone
  has free when the VM starts, less the reserve.
- Growing the root costs the phone its new inode tables once, about 1 %
  of what it grows by (1.3 GB for 110 GB on a Pixel 8 Pro): ext4 zeroes
  them, AVF's crosvm allocates written zeroes, and no trim returns them.
- The guest's free space is the phone's, less a reserve the app keeps (the
  storage balloon, `HostState.storageAvailable` in `go/internal/protocol`).
  A full phone is ENOSPC in the guest, not a failed write under it.
- What the guest deletes goes back to the phone at once: the root mounts
  with `discard`. The agent also trims after each prune
  ([Old generations](updates.md#old-generations)) and at boot, besides
  NixOS's weekly `fstrim` timer, which catches blocks freed while the
  root was mounted without it.
- The System menu shows what the disk takes of the phone and of the guest.
  Reclaim prunes, collects garbage, hard-links identical store files and
  trims.
- Files in `~/.cache` unused for `storage.cacheDays` are deleted, and Nix's
  cache of fetched sources once it's that old.

## Power

- The VM runs until stopped. Android may deep-sleep the phone meanwhile.
- A logind sleep or idle inhibitor in the guest (`systemd-inhibit
  --what=sleep ...`) makes the app hold a wake lock, named in its notification.
  `power.wakeLocks.ignore` lists daemons to disregard; the app has a setting
  to refuse wake locks altogether.
- Memory a guest with a GUI touches stays the app's until the VM stops: it
  runs on RAM the app maps ([Guest RAM](gui-protocol.md#guest-ram)), which
  AVF's memory balloon can't hand back to Android. Size the VM's memory for the
  most the guest will use. Without a GUI, or where the app can't map guest
  RAM, free guest memory goes back through the balloon.
- The app goes by the guest's last config, so after turning `gui.enable` on or
  off, restart the VM. Until then a new GUI's frames cross the slower stream.
- Android 17 limits each app's memory by the phone's RAM
  ([App memory limits](https://developer.android.com/about/versions/17/behavior-changes-all)),
  and the VM counts as the app's on either kind of RAM. The limit is lower while
  the app isn't in front, despite its foreground service: a guest that uses more
  than that can freeze the phone until the app comes back to the front. On a
  phone with limits, `/vendor/etc/memory-limiter-config.xml` holds them, and the
  memory setting warns of a VM over them.

## What the module trims on AVF

To keep the image small and idle wake-ups rare, the module's AVF settings
(under `avf.enable` in `nix/module.nix`) change some NixOS defaults with
`mkDefault`; set them back in your config. The ones you'll notice:

- No flake registry or `NIX_PATH` entry pinning nixpkgs to the system's.
- No NixOS manual, info or doc outputs (man pages stay), no
  `environment.defaultPackages`.
- zram swap on, systemd-oomd off.
- The store hard-links identical files (`nix.settings.auto-optimise-store`),
  and coredumps keep a small `MaxUse`.

## Other hypervisors

`pocketnix.guest.avf.enable = false` drops the AVF platform and keeps the
agent. This is how the NixOS tests run the guest under QEMU.

## Secrets

Write them into the image at provision time instead of the store:

```bash
pocketnix provision --image .#nixosConfigurations.phone \
  --inject /etc/ssh/ssh_host_ed25519_key=./host_key
```

With a known host key, agenix or sops-nix can decrypt on the first boot.
