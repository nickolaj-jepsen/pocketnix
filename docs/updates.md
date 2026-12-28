# Updates

A guest you configure in your own flake never evaluates or builds Nix on the
phone: every update arrives as a finished system path. You push it from a
desktop with `nixos-rebuild`, as for any NixOS machine, or the guest pulls it from a
build host, a URL your CI publishes, or both. A guest the app manages is the
exception: it rebuilds its own flake (see [A managed guest](#a-managed-guest)).
However a system arrived, **System and updates** in the app shows it, rolls back and lists
generations; checking and updating there need a source to pull from.

## Pushing from a desktop

```bash
nixos-rebuild switch --flake .#phone --target-host alice@phone-usb --sudo --use-substitutes
```

The desktop evaluates and builds, and copies the result. With `--use-substitutes`
the guest downloads what its caches have, so only the rest goes through ssh. The guest
is any host ssh reaches: over the network, or over USB with `pocketnix ssh-proxy` as
the ssh `ProxyCommand`:

```
Host phone-usb
  User alice
  HostKeyAlias phone
  ProxyCommand pocketnix ssh-proxy
```

`pocketnix deploy` runs plain `ssh phone-usb`, so it needs that `User`; without
one, pass `--host alice@phone-usb`. For the compositor it has to be the guest's
session user, since deploy goes through `systemctl --user`.

What you built carries no signature the guest knows, and its Nix takes such paths
only from a trusted user. The template trusts its own:

```nix
nix.settings.trusted-users = ["alice"];
```

- That user can write anything into the store, as root can. It's no more than
  `security.sudo.wheelNeedsPassword = false` gives them already. Where sudo asks for a
  password, sign the paths instead (`nix store sign`) with a key in the guest's
  `nix.settings.trusted-public-keys`, and add `--ask-sudo-password`. Install the
  guest with the key already in its configuration: it takes no signed path before
  it knows the key.
- A guest installed without the setting refuses the push that brings it. Where sudo
  asks for no password, copy that one system as root first, and `nixos-rebuild` finds
  it there:

  ```bash
  sys=$(nix build --no-link --print-out-paths .#nixosConfigurations.phone.config.system.build.toplevel)
  nix copy --no-check-sigs --substitute-on-destination --to 'ssh-ng://alice@phone-usb?remote-program=sudo%20-n%20/run/current-system/sw/bin/nix-daemon' "$sys"
  ```

To try a build of the agent without a new system, see [Deploying a dev build to a phone
guest](development.md#deploying-a-dev-build-to-a-phone-guest).

## Pulling from the phone

```mermaid
flowchart TD
  check[Check for update] --> bh{build host set?}
  bh -- yes --> build[ssh: build host evaluates and builds]
  build -- ok --> fetch
  build -- unreachable --> pub
  bh -- no --> pub{published URL set?}
  pub -- yes --> url[fetch the path from the URL]
  url --> fetch[substitute from caches,<br/>copy the rest over ssh]
  fetch --> verify[name and hostname match this host?]
  verify --> switch[nix-env --set + switch-to-configuration]
```

### Sources

```nix
pocketnix.guest.updates = {
  # Builds <flake>#nixosConfigurations.<hostName> on the build host.
  buildHost = {host = "pocketnix-build@desktop"; flake = "github:alice/nixos";};
  # Fallback: a URL whose body is the toplevel store path, in a cache the guest trusts.
  published.url = "https://ci.example.com/phone/toplevel";
  checkInterval = "6h"; # background checks only report; null disables them
};
# The agent ssh's in BatchMode with the guest's host key: the build host must be known.
programs.ssh.knownHosts.desktop.publicKey = "ssh-ed25519 ...";
```

- Build host: any machine with Nix that accepts the guest's ssh host key.
  It runs `nix build --refresh --print-out-paths <installable>`. The guest
  then substitutes what its caches have and copies only the rest from the
  build host.
- Published path: CI builds the system, pushes it to a binary cache, and
  publishes the toplevel path as one line of text at an https URL. The guest
  fetches it with `--max-jobs 0`, substituting only. No build host needs to be
  up.
- A check asks the build host first and falls back to the published path.
- An answer must be named `nixos-system-<host>-...`, and the fetched system's
  `etc/hostname` must match, before it becomes a generation.

### The build host's side

`nixosModules.buildHost` adds an untrusted user whose ssh key, per guest, can
only build that guest's system and serve the copy. A stolen phone gets no
shell on your desktop.

```nix
imports = [pocketnix.nixosModules.buildHost];
pocketnix.buildHost = {
  enable = true;
  guests.phone = {
    publicKey = "ssh-ed25519 ..."; # the guest's /etc/ssh/ssh_host_ed25519_key.pub
    installable = "github:alice/nixos#nixosConfigurations.phone.config.system.build.toplevel";
  };
};
```

Inject the guest's host key at provision time so you know its public key in
advance (see [Configuration](configuration.md#secrets)).

## Applying

- Nothing applies on its own. Background checks show "update available"; you
  tap Update.
- On a metered network the app asks first, and checks skip while the phone is
  offline.
- The switch runs in its own unit (`systemd-run`), as nixos-rebuild does, so
  closing a tab can't interrupt it. A switch reloads the agent rather than
  restarting it, so open tabs survive.
- A switch leaves a running compositor alone, since its windows die with it. An
  agent restarted after a switch hands the GUI stream to that compositor, and one
  too old to take the handover leaves the GUI not running until a reboot or
  `systemctl --user restart pocketnix-compositor`.
- A new agent binary takes over at the next boot. The app offers a reboot
  when the running system isn't the booted one. The agent refuses a reboot while it
  switches.

## A managed guest

`nixosModules.managed` is the guest the app sets up from the release's base
image. Its system is the flake in `/etc/nixos`, seeded on first boot:

- `pocketnix.json` holds what the app sets: the user and the service switches
  under Packages and services, and how many older generations to keep under
  System and updates. The app owns it and keeps a copy, and a disk that
  lacks it is rebuilt from that copy when it connects. Desktop apps is
  `pocketnix.guest.gui.enable`, so with it the guest's windows also bring
  their sound and share the clipboard ([Desktop apps](gui.md)).
- `configuration.nix` is yours, for anything the switches don't cover. Update
  applies what you change in it, also when there's nothing newer. The
  app doesn't keep a copy, so a fresh disk starts from the seed's. See
  [Backup and restore](recovery.md) to take it and your home with you.
- `flake.nix` pins one pocketnix release, whose nixpkgs the guest uses, so
  the cache has what it needs. Update moves the pin to the app's own version.

A check evaluates the flake under a CPU quota
(`pocketnix.guest.managed.cpuQuota`) and plans the build: what it downloads,
and which packages it would compile because no cache has them. Update asks
before compiling anything; configuration files build without asking.

Packages added in the app go to the user's Nix profile (`nixpkgs#<attr>`,
the system's own nixpkgs), with no rebuild. Each Update moves them to the
new nixpkgs too; one that would compile on the phone stays where it is, and
the update log says so. Running one from the launcher
fetches it into a profile the next boot empties.

### From a terminal

`nixos-rebuild` applies your changes to `configuration.nix` too, once the app has
rebuilt the guest for the first time (that writes `flake.lock`):

```bash
nixos-rebuild dry-build       # what it would download and build
nixos-rebuild switch --sudo
```

- Run it as your user, not under `sudo`: its builds then go through the Nix daemon,
  which keeps to the CPU quota. Evaluation doesn't, so the phone may lag for a while.
- It compiles what no cache has without asking, so look at the dry run first.
- It builds the release `flake.nix` names. Update moves that, and a check moves one
  left behind the running system.
- The app writes its own copy of `pocketnix.json` back when it connects: change the
  user and the services under **Packages and services**.
- With `/etc/nixos` in git, `git add` new files, `pocketnix.json` and `flake.lock` included:
  `nixos-rebuild` leaves out what git doesn't track. Update doesn't look at git.

## Old generations

After each boot, and after each switch from the app, the agent deletes the system
generations besides the running, the booted and the next to boot that
`pocketnix.guest.updates.keepGenerations` doesn't keep (null keeps them all),
and a managed guest's package profile generations beyond its current one and
as many others. Then it collects the garbage and trims, which hands the space
back to the phone. A managed guest sets the number under System and updates in
the app.

## Rollback

Generations come from the system profile. Rolling back switches to an older
one (`nix-env --switch-generation`, then `switch`). With `keepGenerations`
at 0, the only older one is the booted system, and once a boot of the new one
prunes, there is none.

A guest set up in the app starts out keeping the generation before, so an update
can also be undone after the reboot. What that one doesn't share with the newer
system stays on the phone, the packages added in the app at their older versions
included: little after a change in Packages and services, and almost a second
system after an update that brings a new nixpkgs. The app can set it back to
none.

## A generation that won't boot

- systemd-boot doesn't wait (the module's `boot.loader.timeout`).
- **Start with boot menu**, on [the VM's page](gui.md#a-hosts-page), taps a key on the
  console during boot, so systemd-boot shows its menu in the console, which the
  app opens. Pick an older generation there: the menu lists only those pruning
  kept (see Old generations).
- The app offers this when the agent is late to connect.
- A checkpoint from before the change goes back further, files included: see
  the next section.

## Try something, then keep or discard it

**Checkpoint**, on [the VM's page](gui.md#a-hosts-page), makes a copy of the VM's
disk beside it, before an upgrade or anything else you may regret. There's one at
a time.

- Making one shuts the VM down, copies what the disk holds, and starts the VM
  again if it was up. The copy can be cancelled, and a failed one leaves the
  disk as it was.
- **Delete** deletes the copy, with the VM running on.
- **Restore** makes the copy the disk again. Everything done in the guest
  since is lost, its files included, and a managed guest's services and
  packages go back with it. The VM shuts down for that too. It works when the
  guest no longer answers: the app then offers Checkpoint beside the boot menu.
- If the app can't put the services and packages back, the VM stays off until
  it can, or the guest would be rebuilt to the newer ones. Starting it tries
  again. Ones it can't read it forgets, and says so.
- It's a short undo, not a backup: it's on the same phone and goes with the
  app's data. For that, see [Backup and restore](recovery.md).

What it takes of the phone: [Storage](configuration.md#storage).
