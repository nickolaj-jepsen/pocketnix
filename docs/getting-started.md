# Getting started

There are three ways in. The first two run a VM on the phone:

- **Without a NixOS flake**: install the app (from the GitHub releases, or
  through Obtainium; its "Include prereleases" follows main), grant it the two AVF permissions once from a computer
  (see [Permissions](#permissions)), open it, and fill in the setup form. It
  downloads a NixOS image and configures it from the app; Configure changes
  it later. On a phone without AVF there's nothing to grant and no computer
  involved: the same guest runs emulated, under QEMU, and far slower. A boot takes
  minutes, and the app says so. The rest of this page is for the other way.
- **Your own flake**: describe the guest in Nix and provision it from your
  computer, as below. `pocketnix provision` without `--image` does the first
  way's setup over adb instead.
- **Another machine**: a phone needs no AVF, and no adb, to reach a Linux machine
  over ssh ([A remote machine](#a-remote-machine)).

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

These are for a VM on the phone.

- A phone whose AVF runs non-protected custom VMs (see [Tested
  devices](#tested-devices)). The app's first screen lists anything missing,
  and `pocketnix doctor` checks a phone over adb before anything is installed.
  On a phone without AVF that screen offers the setup form and a machine to
  connect to, and asks for no adb.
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

A phone is listed here once it has a `pocketnix doctor` report and has booted
a VM in the app.

| Phone | OS | Android | Kernel | doctor | Boots |
|---|---|---|---|---|---|
| Pixel 8 Pro | GrapheneOS | 17 | android14-6.1 | ok | yes |

To add your phone, run the doctor with the phone on adb and the app
installed:

```bash
nix run github:nickolaj-jepsen/pocketnix -- doctor --json
```

`pocketnix doctor -h` explains the verdict and lists the other flags. Then
try a boot, and file a [device
report](https://github.com/nickolaj-jepsen/pocketnix/issues/new?template=device-report.yml)
with the JSON and what happened. A phone that fails is worth a report too,
though it won't get a row.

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
  app's Settings can change later.
- An existing disk is never replaced without `--replace`, which destroys it.
- `pocketnix provision -h` lists every flag.

## 4. First boot

- The app opens the console tab and shows the boot. The first boot grows the
  root filesystem to fill the disk.
- Once the agent connects, a shell tab opens as `pocketnix.guest.user`.
- Start and stop the VM from the app, its notification, or the Quick Settings
  tile. Stop shuts the guest down cleanly.

## 5. Reach it from your desktop

Forwards listen on the phone's `127.0.0.1` (`lan = true` opens one to the
network). Over USB:

```bash
adb forward tcp:2022 tcp:2022
ssh -p 2022 alice@127.0.0.1
```

or use `pocketnix ssh-proxy` as an ssh `ProxyCommand` (see
`pocketnix ssh-proxy -h`). A VPN in the guest, such as Tailscale, works too.

## A remote machine

The agent and the compositor can run on another Linux machine instead of a
phone's VM, reached over ssh: each of the agent's streams is one ssh channel to
its unix socket. They run as one ordinary user, never root, and the phone can't
rebuild, reclaim, power off or re-time the machine, or get its listeners offered
(`remoteAgentConfig` in `nix/gui-units.nix` and the agent's `--no-power` flag). Terminal tabs and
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

With home-manager, on NixOS or any other Linux, `homeManagerModules.remote` has
the same services and options, without `user`, since they run as the home's user:

```nix
{
  imports = [pocketnix.homeManagerModules.remote];
  pocketnix.remote.enable = true;
}
```

- Home-manager can't make a user linger, so enable it on the system side:
  `users.users.alice.linger = true` on NixOS, `sudo loginctl enable-linger alice`
  elsewhere. Without it the services run only while that user is logged in. The
  app's own ssh connection counts as a login and brings them up, so the app can
  still connect, perhaps on a retry, but seconds after the last login ends the
  services stop, and every tab and window with them.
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
⋮ → Guests → Add a machine.

1. Fill in the host and user; the port starts at 22. The form shows the line above with
   the app's key, ready to copy. Get it into `~/.ssh/authorized_keys` on the
   machine, however you reach that from your phone.
2. Save. The first connection stops at the machine's host key, and the app shows its
   fingerprint. Compare it with what `ssh-keygen -lf` prints there for a file such as
   `/etc/ssh/ssh_host_ed25519_key.pub`, then trust it. It's pinned from then on.
3. A terminal tab opens on the machine.

If the machine refuses the key, a banner says so and has a button to copy it again;
Connect tries again. If the agent isn't running there, or the connection drops, a banner
says what the last try found after a few seconds, and the app keeps trying: at once when it
comes back to the front or the network changes.

A key that later differs from the pinned one is refused, with the old and new
fingerprints side by side. Confirming re-pins it, and until you do nothing is
sent past the key exchange. Editing a guest's host keeps its pin, so pointing it
at another machine asks the same question.

Switching guests under ⋮ → Guests ends the tabs and windows of the one you leave. A
VM on the phone keeps running behind a remote. On a remote, Disconnect only closes
the app's connection, and the phone's Reboot, boot menu, console tab and System and
updates aren't offered, since they'd be about the phone's VM.

### What crosses to the machine

The active guest is where the phone's data goes, so with a machine active it leaves the phone:

- Android's share sheet sends to the active guest (`~/Inbox`, by default) at once, without
  asking which, and the toast names it. Other apps can use the share sheet too.
- The clipboard syncs to the connected guest whenever the app gains focus. A clip marked
  sensitive stays on the phone, as text, types and bytes; pasting it into a tab yourself
  still works, and a Wayland app on the machine means retyping it. The mark
  (`EXTRA_IS_SENSITIVE`) is the copying app's choice, so a password manager that doesn't set
  it is an ordinary clip, and syncs.
- The phone's network, battery and power-saving state go there as to a VM.

What the machine can do to the phone is less: its config can't open a phone port. Its
`forwards` arrive as offers, like its listeners, and any it gets stay on the phone's
`127.0.0.1` whatever `lan` says. An offer can't say UDP, so its UDP forwards do nothing.
An allowed forward keeps the address the notification named, on any guest.

## Things to know

- Uninstalling the app, or clearing its data, deletes the VM's disk. Back up
  state you care about from inside the guest; the system itself rebuilds from
  your flake.
- The VM lives in the app's process. If the app crashes, the guest loses power.
- Only one networked VM can run on a phone at a time, across all apps.
- Don't build your own flake on the phone. Updates arrive pre-built ([Updates](updates.md)).
