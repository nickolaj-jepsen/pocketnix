# Getting started

To provision your own flake, start with the [requirements](#requirements).
To reach a machine you already have instead of running a VM on the phone, see
[A remote machine](#a-remote-machine).

## Run Linux on this phone

1. Install the APK from the [latest release](https://github.com/nickolaj-jepsen/pocketnix/releases/latest)
   and open it. If you use Obtainium instead, leave “Include prereleases” off for
   tagged releases, or turn it on to follow tested builds from main.
2. If the app lists missing AVF permissions, [grant them once over adb](#permissions).
   If it offers emulation instead, there's nothing to grant: the same guest runs
   under QEMU without a computer. Expect a boot to take minutes.
3. Fill in the setup form. The app downloads and configures NixOS, then opens a
   [terminal](#4-first-boot). **Packages and services**, on
   [the VM's page](gui.md#a-hosts-page), changes your choices later.

You don't need a Nix installation for this route. If you already have the CLI,
`pocketnix provision` without `--image` starts this setup over adb instead.

## Permissions

Only the adb shell can grant them, so the app can't ask for them itself:

```bash
adb shell pm grant dev.nickolaj.pocketnix android.permission.MANAGE_VIRTUAL_MACHINE
adb shell pm grant dev.nickolaj.pocketnix android.permission.USE_CUSTOM_VIRTUAL_MACHINE
```

They last until the app is uninstalled; USB or wireless debugging can be
turned off again afterwards.

### Granting the permissions without a PC

This route is untested with pocketnix. [Shizuku](https://github.com/RikkaApps/Shizuku) runs as the adb
shell user, so its `rish` shell can run the same `pm grant`s from a terminal
app on the phone:

1. Start Shizuku over Wireless debugging, as its [setup
   guide](https://shizuku.rikka.app/guide/setup/) describes. You pair it once,
   but have to start it again after every reboot. On GrapheneOS, Shizuku may
   only start with Settings > Security > Secure app spawning turned off.
2. In Shizuku, "Use Shizuku in terminal apps" > "Export files" writes `rish`
   and `rish_shizuku.dex`. Move both into the terminal app's own home
   directory: on Android 14+ the dex has to be read-only, and `rish` can't
   `chmod` it on shared storage.
3. Tell `rish` which app it runs in, then grant both permissions. The terminal
   app asks for Shizuku's permission the first time:

   ```bash
   export RISH_APPLICATION_ID=com.termux   # the terminal app's package id
   sh rish -c 'pm grant dev.nickolaj.pocketnix android.permission.MANAGE_VIRTUAL_MACHINE'
   sh rish -c 'pm grant dev.nickolaj.pocketnix android.permission.USE_CUSTOM_VIRTUAL_MACHINE'
   ```

The grants last as long as the adb ones. Stop Shizuku afterwards: while it runs,
an app holding its permission acts as the adb shell, which can replace the VM's
disk.

## Requirements

For provisioning your own flake from a computer:

- A phone whose AVF runs non-protected custom VMs (see [Tested devices](#tested-devices)).
  `provision` checks AVF over adb before installing anything. For a phone without
  AVF, use [setup in the app](#run-linux-on-this-phone) to run under QEMU.
- USB debugging on the phone, and `adb` on your machine (provisioning needs it
  once).
- Nix with flakes, on a machine that can build `aarch64-linux`:
  - an aarch64 Linux machine or remote builder, or
  - x86_64 with `boot.binfmt.emulatedSystems = ["aarch64-linux"];`. Most of the
    closure comes from cache.nixos.org, and the agent, compositor and kernel
    from the pocketnix cache; without it they build under emulation.
- The pocketnix cache: the template's flake offers it, and Nix asks once to
  accept it (or pass `--accept-flake-config`). Unless you're a trusted Nix user,
  Nix uses it only if `https://pocketnix.cachix.org` is in your
  `nix.settings.trusted-substituters`; you can also add it, with the key from
  pocketnix's `flake.nix`, to `nix.settings.substituters` and
  `trusted-public-keys`. A flake whose pocketnix input `follows` its own
  nixpkgs builds the agent and compositor itself.
- Free space on the phone for the guest. The disk takes only what the guest
  writes ([Storage](configuration.md#storage)).

### Tested devices

These are observations for particular builds, not promises about every phone of
that model. Reaching a shell under QEMU doesn't establish that AVF works; an
AVF doctor verdict isn't a boot test either.

| Phone | OS / Android | App version | Outcome | Report |
|---|---|---|---|---|
| Pixel 8 Pro | GrapheneOS / 17 (android14-6.1) | Not recorded | AVF reached a shell | [Original maintainer result](https://github.com/nickolaj-jepsen/pocketnix/commit/9abca7d1d42b059d9376de9b1d0c4dc390aa9c47) |

To report your phone, try a boot in the app. If you have adb, also run:

```bash
nix run github:nickolaj-jepsen/pocketnix -- doctor --json
```

File a [device report](https://github.com/nickolaj-jepsen/pocketnix/issues/new?template=device-report.yml)
with the app version, OS build, engine and what happened. Blocked attempts
belong in the table too: include where it stopped. Link each new result to
its report; if two builds behave differently, keep both observations.

## 1. Describe the guest

Add the module to an `aarch64-linux` NixOS configuration, or start a flake
from the template:

```bash
nix flake init -t github:nickolaj-jepsen/pocketnix
```

Its [`configuration.nix`](../templates/default/configuration.nix) is a useful
start, with ssh through a port forward; rename its user and host.
[`example/configuration.nix`](../example/configuration.nix) is a fuller one,
and [Configuration](configuration.md) covers the rest.

## 2. Get the app

`provision` installs the release APK matching its own version from this
repo's GitHub releases, unless the app there is already as new: a prerelease
from main stays. If its version has no release, or to run your own
build, build a debug APK and pass it in:

```bash
git clone https://github.com/nickolaj-jepsen/pocketnix && cd pocketnix
nix develop --command ./gradlew assembleDebug
# then add to provision: --debug --apk app/build/outputs/apk/debug/app-debug.apk
```

`nix develop` needs the QEMU binaries the APK carries. It downloads them from the
pocketnix cache for a commit main's CI has built, and otherwise cross-builds them with
the Android NDK the first time, which takes minutes and a few GB. They're modified QEMU
under the GPL: their store path holds the licence, the changes and where the source is,
and `nix build .#qemu-android-source` gives you that source from any checkout.

The debug app (`dev.nickolaj.pocketnix.debug`) installs next to the release
app with its own VM and disk.

## 3. Provision

With the phone on adb:

```bash
nix run github:nickolaj-jepsen/pocketnix#provision -- \
  --image .#nixosConfigurations.phone \
  --inject /etc/ssh/authorized_keys.d/alice=$HOME/.ssh/id_ed25519.pub --mode 0644
```

```mermaid
sequenceDiagram
  participant CLI as pocketnix provision
  participant Phone as phone (adb)
  CLI->>CLI: build the image with this machine's tools
  CLI->>CLI: copy it, write --inject files into the copy
  CLI->>Phone: install the APK
  CLI->>Phone: pm grant the AVF permissions
  CLI->>Phone: push the image in compressed chunks
  CLI->>Phone: start the VM
```

- `--inject <guest path>=<file>` puts secrets (ssh host keys for agenix,
  authorized keys) into the image without them entering the Nix store.
  Repeatable; `--mode` applies to the one before it.
- `--memory` and `--cpus one|all` set the VM's hardware, which the
  [VM's page](gui.md#a-hosts-page) in the app can change later. A VM that resets while booting on
  several cores can be started with `--cpus one`.
- An existing disk is never replaced without `--replace`, which destroys it.
  A [checkpoint](updates.md#try-something-then-keep-or-discard-it) of it stays:
  Restore in the app goes back to that guest.
- `pocketnix provision -h` lists every flag.

## 4. First boot

- The app's launcher shows how far the boot is, and its Console button opens the
  guest's console. The first boot grows the root filesystem to fill the disk.
- Once the agent connects, a terminal opens as `pocketnix.guest.user`.
- Start and stop the VM from the app, its notification, or the Quick Settings
  tile, whichever host you're on. Stop shuts the guest down cleanly. It asks first
  while a terminal runs or a window is open.
- Allow the app's notifications. The guest's questions, port offers and alerts are lost
  without them; **Notifications** in Settings says when they are off and opens Android's page,
  and a banner says so once a question was lost. Shut the VM down before you turn them off:
  Android closes the app as you do, which cuts the VM's power.

## 5. Reach it from your desktop

Forwards listen on the phone's `127.0.0.1` (`lan = true` opens one to the
network). Over USB:

```bash
adb forward tcp:2022 tcp:2022
ssh -p 2022 alice@127.0.0.1
```

or use `pocketnix ssh-proxy` as an ssh `ProxyCommand` (see
`pocketnix ssh-proxy -h`). A VPN in the guest, such as Tailscale, works too.

From here on the guest updates like any NixOS machine, with
`nixos-rebuild --target-host` ([Pushing from a desktop](updates.md#pushing-from-a-desktop)).

## A remote machine

The agent and the compositor can run on another Linux machine instead of a
phone's VM, reached over ssh: each of the agent's streams is one ssh channel to
its unix socket. They run as one ordinary user, never root, and the phone can't
rebuild, reclaim, power off or re-time the machine, or get its listeners offered
(`remoteAgentConfig` in `nix/gui-units.nix` and the agent's `--no-power` flag). Terminals and
Wayland apps work, drawn by the compositor and sent compressed on the stream, since a
remote has no guest RAM. Shared Android folders don't: they need a root agent,
and the agent's features map says so.

The socket is `$XDG_RUNTIME_DIR/pocketnix/agent.sock`, in a directory only that
user can enter. The agent also refuses any peer but root and its own user, and
this build doesn't listen on TCP at all.

On NixOS, with `nixosModules.remote` (its options are `pocketnix.remote.*` in
[Options](options.md)):

```nix
{
  imports = [pocketnix.nixosModules.remote];
  pocketnix.remote = {
    enable = true;
    user = "alice";
  };
}
```

The user lingers, so the services run without a login. A desktop of the
machine's own carries on undisturbed: the compositor has its own Wayland
display, which only the app's tabs and the apps it launches see.

With home-manager, on NixOS or any other Linux, `homeModules.remote` has
the same services and options, without `user`, since they run as the home's user:

```nix
{
  imports = [pocketnix.homeModules.remote];
  pocketnix.remote.enable = true;
}
```

- Home-manager can't make a user linger, so enable it on the system side:
  `users.users.alice.linger = true` on NixOS, `sudo loginctl enable-linger alice`
  elsewhere. Without it the services run only while that user is logged in. The
  app's own ssh connection counts as a login and brings them up, so the app can
  still connect, perhaps on a retry, but seconds after the last login ends the
  services stop, and every terminal and window with them.
- `POCKETNIX_GUEST_SOCKET` comes from `home.sessionVariables`, for the user's
  own programs to find the agent: `programs.bash`, `programs.zsh` and
  `programs.fish` read it in login shells, and any other shell has to source
  `hm-session-vars.sh`. Tabs get it from the agent either way.
- Outside NixOS, the user's manager doesn't know about the Nix profile, and the
  compositor lists apps by the manager's `XDG_DATA_DIRS` and `PATH`. For it to list
  `home.packages`, set `targets.genericLinux.enable = true` and
  `systemd.user.sessionVariables.PATH = "${config.home.profileDirectory}/bin:$PATH"`.

On any Linux with Nix, in the foreground until interrupted:

```bash
nix run github:nickolaj-jepsen/pocketnix#remote-agent
```

It needs `$XDG_RUNTIME_DIR` to be a directory only this user can enter, as a login
session's is, and refuses to start beside another copy or the services above. Its
config is a file in the store, with no secrets in it.

Both modules load shell hooks in the user's interactive bash, zsh and fish (turn them off
with `pocketnix.remote.terminal.shellIntegration`), which report the working directory
and mark prompts and command output for the app. They act only in the app's own
sessions, not in your other terminals or logins. On a machine set up by hand, install
the package once and add the one line for your shell to its startup file, after any
prompt framework's init (`pocketnix.zsh` for zsh; fish writes it as
`test -r … ; and source …`, and from version 4 needs no hooks):

```bash
nix profile install github:nickolaj-jepsen/pocketnix#pocketnix-remote
```

```bash
[ -r ~/.nix-profile/share/pocketnix/shell-integration/pocketnix.bash ] && source ~/.nix-profile/share/pocketnix/shell-integration/pocketnix.bash
```

The app's key needs socket forwards, and one command if the record has no socket path
(it asks the machine for its runtime directory):

```text
restrict,port-forwarding ssh-ed25519 AAAA… pocketnix
```

- Don't add `permitopen`: it can't name a unix socket, and any `permitopen`
  refuses every socket forward.
- sshd must allow it: `AllowTcpForwarding` set to `no`, or `DisableForwarding`,
  also refuses socket forwards, whatever `AllowStreamLocalForwarding` says. The
  NixOS module checks its own machine's `services.openssh.settings`.
- This key can reach the agent, and so has that user's shell. It can also
  forward to any other socket or local port that user can reach, run commands, and
  open listeners on the machine: `restrict` leaves exec and `-R` alone.
- To try it from a computer, forward the socket and talk to the agent as the app does:

  ```bash
  ssh -N -L /tmp/agent.sock:/run/user/1000/pocketnix/agent.sock alice@machine &
  pocketnix agent --connect unix:/tmp/agent.sock exec
  ```

### Adding it in the app

Add a machine from the first screen's "Connect to a machine", or later from
⋮ → Hosts → Add a machine.

1. Fill in the address and user; the port starts at 22. The form shows the line above with
   the app's key, ready to copy. Get it into `~/.ssh/authorized_keys` on the
   machine, however you reach that from your phone.
2. **Connect**. The first connection stops at the machine's host key, and the app shows its
   fingerprint. Compare it with what `ssh-keygen -lf` prints there for a file such as
   `/etc/ssh/ssh_host_ed25519_key.pub`, then trust it. It's pinned from then on.
3. A terminal opens on the machine.

If the machine refuses the key, a banner says so and has a button to copy it again;
**Try again** in the launcher connects once more. If the agent isn't running there, or the
connection drops, a banner says what the last try found after a few seconds, and the app
keeps trying: at once when it comes back to the front or the network changes.

A key that later differs from the pinned one is refused, with the old and new
fingerprints side by side. Confirming re-pins it, and until you do nothing is
sent past the key exchange. Editing a machine's address keeps its pin, so pointing it
at another machine asks the same question.

Several hosts can be up at once, the phone's VM among them. Tap one under Hosts, in ⋮,
to go to it: the terminals and windows of the one you leave stay, and it stays
connected ([The shell](gui.md#the-shell) has the quicker ways between them). On a remote,
Disconnect only closes the app's connection: what runs in its terminals goes on, and they
come back when you connect again, as Enter in one of them does too, unless `pocketnix.remote.terminal.detachedTimeout` ended them first.
Its [page](gui.md#a-hosts-page) has no Reboot, boot menu, console or System and updates, which
are the phone's VM's. On a phone that can't run a VM, Hosts has your machines alone
once you're on one, and says so while there's none.

### Notifications while disconnected

A connected machine's notifications reach you whichever host you're on. To get them while
it's disconnected too, turn on **Notifications while disconnected** on
[its page](gui.md#a-hosts-page). The buttons of a notification answer the machine that sent
it, and none of them switches hosts. The line under the switch, like the machine's in Hosts,
says which terminals run on it, or why no notifications come.
If you removed the app's key or the host key changed, they stop and the line says so: go to
the machine once, or turn them off and on.

They keep an ssh connection open, and pocketnix's own notification with it, until
you turn them off. After Android ends the app, they start again when you open the app or
start a host. After **Disconnect**, or a connect that failed, the app waits a moment before
it asks the machine for notifications again.

### What crosses to the machine

The phone's data goes to the guests that are connected, so with a machine among them it leaves the phone:

- Android's share sheet sends to the connected guest (`~/Inbox`, by default) at once, and the
  toast names it. With several connected it asks which. Other apps can use the share sheet too.
- Your phone's clipboard isn't shared automatically with a remote machine by default.
  You can still paste into a terminal yourself. For automatic sharing on focus,
  turn on **Send this phone's clipboard** on that machine's page.
  This applies only to that connection, not your local VM or another
  remote; changing the endpoint or pinned host key needs fresh consent. Even with sharing on, clips
  marked sensitive stay on the phone; a secret that its copying app didn't mark
  sensitive is shared like any other clip. Copying *from* the machine can still set
  Android's clipboard with sharing off. Either way only the guest you're on takes part.
- The phone's network, battery and power-saving state and its theme go to every connected
  machine as to a VM.

A disconnected machine with notifications on gets none of this: the answers to its
notifications, the app's version and what it asks to list the terminals are all that's sent.

What the machine can do to the phone is less: its config can't open a phone port. Its
`forwards` arrive as offers, like its listeners, and any it gets stay on the phone's
`127.0.0.1` whatever `lan` says. An offer can't say UDP, so its UDP forwards do nothing.
An allowed forward keeps the address the notification named, on any guest.

## Things to know

- Uninstalling the app, or clearing its data, deletes the VM's disk.
  [Back up the files you want to keep](recovery.md); rebuilding the system
  from your flake doesn't restore them.
- The VM lives in the app's process. If the app crashes, the guest loses power.
- Only one networked VM can run on a phone at a time, across all apps.
- Don't build your own flake on the phone. Updates arrive pre-built ([Updates](updates.md)).
