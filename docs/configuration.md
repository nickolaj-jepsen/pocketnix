# Configuration

Two places hold configuration:

- The NixOS module (`pocketnix.guest.*`) owns what changes with the system.
  The agent sends it to the app on connect, and a `switch` applies it live.
- The app's settings own what must be known before boot (the VM's hardware
  and network) and what only the phone can name (which Android folders to
  share). The exceptions are `pocketnix.guest.gpu.enable`, which asks for the
  GPU, and `pocketnix.guest.gui.enable`, which decides the kind of RAM ([Power](#power)):
  the VM's next start goes by them ([Design rules](architecture.md#design-rules)). So are
  `pocketnix.guest.jobs`, which tell the app when to start the VM ([Jobs](#jobs)).

A guest the app sets up (`nixosModules.managed`) is configured from the app;
its `/etc/nixos/configuration.nix` takes the options below for anything
else ([A managed guest](updates.md#a-managed-guest)).

Every option, with its default and description, is in
[Options](options.md), generated from [`nix/guest/options.nix`](../nix/guest/options.nix).
This page shows them by topic.

## Terminal

```nix
pocketnix.guest = {
  user = "alice";
  terminal = {
    # Kinds of terminal, in the menu beside the launcher's New terminal. Each runs
    # `$SHELL -l [-c command]`.
    profiles = {
      shell = {};
      tmux.command = "tmux new-session -A -s main";
    };
    defaultProfile = "shell";

    # Keys for the bar while you type, in Termux's extra-keys names. It always has ESC,
    # CTRL, TAB, ARROWS and ENTER; these come after them. Hold a key for its `popup`.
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
- Scrolled back, a terminal stays on the rows you read while programs print.
  Typing or pasting goes to the newest ones.
- One of the bar's keys repeats while held, or sends its `popup` if it has one. TAB
  sends Shift+Tab then, and ESC and ENTER go out once, when you let go. Sliding off a key
  before that sends nothing. In the row of a popped-out window every key repeats, and a
  swipe up sends the `popup`.
- Slide off the arrows key towards an arrow to press it, and stay there to repeat it. A
  tap opens a pad of the four.
- CTRL and the other modifiers apply to the next key after a tap, and stay on after two.
  Held, one applies to every key until you let go.
- The composer sends text through the phone keyboard with autocorrect and
  dictation, as a bracketed paste: **Insert** leaves it at the prompt, and the
  arrow presses Enter too.
- A bell, OSC 9 or OSC 777 notification in a background terminal marks it
  with a dot in the bar and posts an Android notification.
- A hyperlink a program printed (OSC 8, as `ls --hyperlink` prints) is
  underlined, and a tap on it opens it, unless the program reads the mouse;
  other taps bring up the keyboard. Only `http`, `https` and `file` links
  open, and a `file` link only when it's this guest's and under
  `files.root`. A `localhost` link whose port a forward maps elsewhere on
  the phone opens on that port.
- Open link… in a terminal's menu lists the links printed in it, hyperlinks or
  plain URLs, newest first. Behind **More** are Share transcript (the shell's
  scrollback, even from inside a full-screen program) and the reset: on the
  ghostty engine Reset and clear, which erases the screen and the scrollback
  too, and on the Termux engine Reset terminal (modes and colours, not the
  text).
- More… on a selection, or a mouse right-click, opens a menu at the text with
  Paste, Open link… and the reset. On the ghostty engine that menu and the
  command palette also offer Previous prompt and Next prompt, which scroll to
  the prompts a shell marked with OSC 133; without marks they do nothing.

## Sandbox

`pocketnix-sandbox` runs a command on a project and lets you review what it
changed, as a git patch: none of it reaches the real files until you apply it.

```nix
pocketnix.guest.sandbox = {
  enable = true;
  profiles.claude = {
    network.allowedHosts = ["api.anthropic.com" "registry.npmjs.org"];
    environment.fromFiles.CLAUDE_CODE_OAUTH_TOKEN = ".config/claude-token";
    environment.set.CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC = "1";
    home.copy = [".claude/settings.json" ".claude.json"];
  };
};
# A kind of terminal that starts in one.
pocketnix.guest.terminal.profiles.claude.command =
  "cd ~/dev/app && pocketnix-sandbox run --profile claude -- claude";
```

`pocketnix-sandbox run` without a command gives a shell, and without
`--profile` the `default` profile, which has no network and no login. When the
command ends it lists what changed and asks whether to view, apply, discard or
keep it. `pocketnix-sandbox --help` has the rest: `list`, `diff`, `apply` and
`discard` work on sessions you kept, or whose terminal was closed.

It guards against mistakes: an agent that deletes the home, pushes a branch or
installs things. **It is no boundary against hostile code.** The command shares
the guest's kernel and your user, can read the whole project (`.env` included)
and any login its profile gives it, and can send both to any host the profile
allows. That host is all the proxy knows: what else is served behind it passes.

Inside are the project, an empty home with what the profile adds, a `/tmp` of
its own, and the system's programs with those of your profile and devshell. The
project is the git work tree you're in, or the directory itself without one. A
home, a shared Android folder and a project with something mounted inside it are
refused, as is a profile naming a file that isn't there.

Set Claude Code up once outside before using the profile above: without its
`.claude.json`, it starts with its setup, which wants to reach more hosts than
its API. It asks whether to trust the project in each sandbox, unless that file
says so already.

### Logins

Nothing of yours is inside unless the profile says so. In order of preference:

1. `environment.fromFiles`: a long-lived token in a variable, as above.
   Nothing of the home is mounted. For Claude Code it is
   [`claude setup-token`](https://code.claude.com/docs/en/authentication.md)'s,
   in a file only you can read.
2. `home.copy` for settings a program may rewrite, and `home.readOnly` for
   large trees, as a cargo registry. The originals are never written.
3. `home.writable`, for a login that must refresh in place. It is a hole in the
   review: a program that can write `~/.claude` can leave hooks there which
   later run outside.

Don't `copy` a login whose refresh token rotates, as Claude Code's
`.claude/.credentials.json`: a refresh inside can end the login outside, and the
new one goes with the sandbox.

### What applying carries

- `apply` writes nothing if any of the files changed in the project since the
  sandbox started: it names them and keeps the session. Merge by hand from
  `pocketnix-sandbox diff` and the session's `upper/` directory, then discard.
- An apply that is cut short, as by a closed terminal or a guest losing power, leaves
  each file as it was or as it should be. Apply again to finish it: discarding
  then would leave the project with part of the changes.
- Commits, branches and everything else under `.git` stay behind; what was
  committed still shows as changes to the files.
- Also left out: files that the project's or the sandbox's `.gitignore` names
  (counted, and kept in `upper/` while the session is), empty directories,
  permissions other than executable, sockets and fifos.

### What doesn't work inside

- `sudo`, `systemctl --user`, `notify-send` and `pocketnix-guest`: there is no
  setuid program, session bus or agent socket. A bell or an OSC 9 notification
  still gets out through the terminal.
- Nix builds, as the guest's: there is no daemon, so Nix starts an empty store
  in the sandbox's home, which goes with it.
- git over ssh, and any program that ignores `HTTPS_PROXY`: there is no DNS and
  no way out but the proxy. Push after applying.
- Programs installed in the home (`~/.cargo/bin`, `~/.local/bin`), unless
  `home.readOnly` names their directory.
- 32-bit programs, and renaming a directory the project already had: overlayfs
  answers EXDEV, which `mv` handles by copying and some tools don't.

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
  (`pocketnix.guest.forwardOffers`), one for the ports of all hosts. Tap it for an
  Allow for each; a tap alone opens no port. Only `pocketnix.guest.user`'s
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
app's `gui.backend` knob ([Desktop apps](gui.md#full-desktops); the knobs are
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
| `pocketnix-guest ask` | a notification with a button per choice; prints the chosen one |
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

`ask` waits until someone answers, dismisses the notification or kills it, so
`timeout 5m pocketnix-guest ask --choice yes --choice no 'Deploy?'` gives up by
itself. It fails at once with no app connected, and needs an app that knows
questions. A tap on the notification opens the whole question with every choice;
**Not now** there leaves it open.

### Claude Code's permission prompts

Claude Code in a guest or on a remote can ask for permission on the phone too:
a notification with what it wants to run, Allow and Deny. The terminal's own prompt
stays, and the first answer wins. Tap the notification, or its **Allow…**, to
unlock the phone and review the full request before you answer: even an expanded
notification can cut off part of the command. **Not now** leaves the question open.

`pocketnix-guest claude-hook --settings` prints the hooks; merge them into
`~/.claude/settings.json` yourself, as nothing here edits it. They need Claude Code
2.1.335 or later.

- Only the terminal asks when the phone isn't connected, for a subagent's requests,
  for Claude's own questions and plans, and for anything too long for a notification
  to show in full or with characters that could disguise it.
- Swiping the notification away leaves the decision to the terminal.
  Claude Code stops waiting for the phone after the hook's `timeout`, which you
  can set beside its `command`.
- `claude -p` has no prompt of its own: an unanswered question holds the run until
  that timeout, and the call is then denied as it would have been.
- Claude has to reach the agent, so on a remote start it from a pocketnix terminal.
- It's for supervising Claude, not containing it: Claude runs as you, and can
  change its own settings.

## Shared Android folders

Pick folders under **Shared folders** on [the host's page](gui.md#a-hosts-page). They mount in the guest under
`hostFolders.mountPoint`.

- The guest can write to a folder unless its switch is off, or Android gave the app read
  access only.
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
- Desktop apps go light or dark with the phone's theme (`host.colorScheme`, whose
  description says which do).
- Without the app connected, the guest counts as offline and on battery.

## Jobs

The phone can start the VM for work that should happen while nobody looks, such as
a backup each night on the charger:

```nix
systemd.services.backup = {
  wants = ["network-online.target"];
  after = ["network-online.target"];
  serviceConfig.Type = "oneshot";
  script = "${pkgs.restic}/bin/restic backup /home/alice";
};

pocketnix.guest.jobs.backup = {
  conditions = ["charging" "unmetered"];
  minInterval = "24h";
};
```

A job the phone boots the guest for may start before the network is up, hence
`network-online.target`. What each option takes is in [Options](options.md).

- The app learns of jobs when it connects, so start the guest once after adding one.
- Android lets the app start the VM from the background only with unrestricted battery
  use. The app asks for it in a banner once a guest has jobs; after **Don't run them** it
  asks again only when the guest has another one. **Scheduled jobs** on
  [the VM's page](gui.md#a-hosts-page) says what they lack, and a tap there asks as well. The
  app starts none without it, nor with **Let the VM keep the phone awake** off on that page, as
  the phone could then fall asleep in the middle and leave the VM on.
- After the phone restarts, nothing runs before its first unlock. A force-stop of the
  app ends its schedule until you open it again.
- Android picks the moment: a job starts some time after it's due and its conditions
  hold, not at a set hour.
- If a condition ends during a job, for more than a moment, the app stops the unit and
  tries again sooner than `minInterval`. So it does with one that couldn't start. A
  job that ran, failed, took too long or was cut off with the VM waits its full interval.
- The app powers off a VM it started for a job, once no update is under way in the guest.
  It stays on if you open the app on this guest, or a terminal or a window of it, or start
  the VM meanwhile, also by the phone boot setting. A forward or the Files app using the
  guest doesn't count.
- A VM that's up already runs the job and stays up. For a guest you keep running, a
  systemd timer with the targets under [Phone state](#phone-state) does as well.
- Only the guest on the phone has jobs, which run also while another guest is active.
  The app starts no other machine.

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
- A checkpoint
  ([Try something](updates.md#try-something-then-keep-or-discard-it)) takes as
  much of the phone as the disk did when it was made. It's refused unless the
  phone then still has the reserve free and some room for the guest
  (`Checkpoint.GUEST_ROOM`). Until it's restored or deleted, the guest has that
  much less to fill, and what it overwrites takes space of its own.
- **System and updates** shows what the disk, with a checkpoint of it, takes of
  the phone, and what the guest uses.
  **Free up space** prunes, collects garbage, hard-links identical store files
  and trims.
- Files in `~/.cache` unused for `storage.cacheDays` are deleted, and Nix's
  cache of fetched sources once it's that old.

## Power

- The VM runs until stopped. Android may deep-sleep the phone meanwhile.
- A logind sleep or idle inhibitor in the guest (`systemd-inhibit
  --what=sleep ...`) makes the app hold a wake lock, named in its notification. So does a [job](#jobs).
  `power.wakeLocks.ignore` lists daemons to disregard; turning off **Let the VM
  keep the phone awake** on [its page](gui.md#a-hosts-page) refuses wake locks altogether.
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
(under `avf.enable` in `nix/guest/image.nix`) change some NixOS defaults with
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
