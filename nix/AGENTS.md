# Traps in the module, the image and the NixOS tests

The repository's root `AGENTS.md` has the working rules and the traps
that cross directories.

## Traps (verified on a Pixel 8 Pro, GrapheneOS, Android 17)

- Stock nixpkgs kernels (6.1, 6.12, 6.18) return corrupted virtio-blk reads
  under Pixel pKVM (ext4 checksum errors, random SEGVs). Use Google's prebuilt
  guest kernel (`nix/avf-kernel`).
- Multi-vCPU (`match_host`) guests panic on MPAM without `arm64.nompam` on the
  kernel command line.
- u-boot looks for `/EFI/BOOT/BOOTAA64.EFI`, but `bootctl` (and so every
  `switch`) wants `/EFI/systemd/systemd-bootaa64.efi`; the ESP needs both.
- Taking a guest vCPU offline works, but bringing it back can fail under pKVM
  ("CPU4: died during early boot") until the VM restarts.
- Building the image on x86_64 with the guest's own repart tools fails; assemble
  it with the build host's tools but keep the guest's `systemdRepartFlags`
  (`--architecture`). Host-tool repart dereferences top-level symlink store
  paths, so rewrite those `CopyFiles=` lines to `MakeSymlinks=` (see `nix/guest/image.nix`).
- First-boot setup must order like sd-image (`DefaultDependencies=false`, before
  `sysinit.target`), or it cycles with `nix-daemon.socket`.
- Google's kernel has no efivarfs but has `/sys/firmware/efi`: `bootctl status`
  (the version check of a plain `switch`) exits 1 without a word, while
  `bootctl --no-variables …` works. The module makes every switch install.
- logind grants `/dev/snd` only to sessions on a seat; the console on hvc0,
  tabs and the lingering user manager (PipeWire's) have none, so without the
  `audio` group PipeWire sees no card and only root can play.
- crosvm hands AAudio S32LE as 24-bit packed, so every sample misaligns into
  static: the module pins virtio_snd to S16LE.

## Traps (verified on the desktop)

- Google's AVF kernel has no ACPI: under QEMU it needs `-M virt,acpi=off`, or
  edk2 boots it with an empty device tree and it hangs silently.
- An x86_64 host can't assemble the aarch64 image under binfmt: systemd-repart's
  `unshare --map-root-user` fails under qemu-user (`unshare: unshare failed:
  Invalid argument`). `imageBuiltOn` gives x86_64 an image of its own, but
  `checks.aarch64-linux.base-boot` boots the aarch64-assembled one, so only an
  aarch64 builder (CI's aarch64 job) runs it.
- The guest's Nix trusts only root, unless `nix.settings.trusted-users` names the
  user (the template's and the example's do), and even a root `nix-daemon` refuses
  paths built on the desktop for lacking a trusted signature: copy them with
  `nix copy --no-check-sigs` to a daemon run through sudo (`deployRemoteProgram`),
  which works on any guest with passwordless sudo.
  In a store URL `%20` separates the remote program's words; `+` doesn't.
- A `pocketnix deploy` drop-in copies the unit's ExecStart arguments as they
  were at deploy time: a switch that changes them (`agent.listen`, say) shows
  only after a reboot or `pocketnix deploy --remove`. Look for
  `pocketnix-deploy.conf` drop-ins under `/run` when a switch's change is
  missing.
- `deploy-rewrite.nix` points binaries at a guest's library paths, which
  aren't its inputs, so Nix records no reference to them: in the guest a GC
  root on the rewritten path alone keeps none of its libraries, and the
  agent's GC after a switch would delete them under it. `pocketnix deploy`
  also roots the system compositor the libraries came from (`compositor-libs`
  under `/run/pocketnix-deploy`). Its `allowedReferences = []` fails the build
  if a cross store path survives in the binaries.
- The Nix build sandbox has no `/dev/vhost-vsock`, so the NixOS test reaches the
  agent over TCP; `nix run .#boot-example` (outside the sandbox) covers vsock.
- The CLI's pure-Go resolver asks DNS before /etc/hosts under NixOS's nsswitch
  order: in NixOS tests, connect by IP.
- The Nix-built QEMU breaks if the shell leaks an `LD_LIBRARY_PATH` from a
  newer glibc; `nix/qemu-machine.nix` unsets it for its users.
- A NixOS test node that really switches (`switch`, not `test`) needs
  `boot.loader.grub.enable = false`: the test VM's GRUB can't install. Test
  VMs also boot without a system profile; create one before testing generations.
- A guest system for a test's later generation can't be named in that guest's
  own config (its path would depend on itself): build it with `extendModules`
  into `system.build`, and put it on another node.
- With a substituter that doesn't answer, Nix retries 5 times with backoff
  (~5 s) before giving up; the update log shows the warnings.
- systemd 260's autologin no longer prints "(automatic login)": a console
  script (`avf-boot`) waits for the shell prompt instead. Console lines ending
  in `\r` show up blank in Nix logs, and expect's `log_user 0` also stops
  `log_file`.
- `/boot` is mounted umask 0077: checking it in a guest needs root.
- Tabs have no login session, so without lingering there is no user manager
  and no `/run/user/<uid>/bus`; the module lingers the user, which brings the
  session bus up with no login (the NixOS test checks it).
- NixOS gives every unit, user units too, a minimal default `PATH` that
  replaces the user manager's: a unit that must find the profiles' programs
  (the compositor's `Exec`/`TryExec`) needs `enableDefaultPath = false`.
- NixOS leaves polkit off, and without it logind refuses every sleep
  inhibitor but root's ("Access denied"). With it, a user without a logind
  session (a tab, `runuser`, a unit's `User=`) still needs authentication
  for `inhibit-block-sleep`: `wakeLocks.enable` turns polkit on and allows
  `pocketnix.guest.user`. logind (systemd 260) does signal `BlockInhibited`
  and `NCurrentInhibitors` changes.
- `gui.enable` sets `nixpkgs.overlays`, which a NixOS test's read-only pkgs
  refuse: such a test needs `node.pkgsReadOnly = false`.
- NixOS test VMs default `virtualisation.qemu.enableSharedMemory` on, whose
  memfd backend takes over guest RAM after any `-machine memory-backend=` of
  your own: a test that reads guest RAM from a file must turn it off.
- The AVF Image ships no Module.symvers: `vgpu-relinquish` takes CRCs from
  the Image's own modules (`crcs.py`), so imports none of them uses load
  with "no symbol version", and `KBUILD_MODPOST_WARN=1` lets a symbol the
  Image lacks build fine and fail only at load (boot goes on without the
  module). Refresh `sourceRev` and `kernelSource`'s hash with the Image.
- `systemd.user.*` units reach every user's manager: a unit for one user
  needs `unitConfig.ConditionUser`, or a lingering second user runs it too.
- A shell script's background job starts with SIGINT and SIGQUIT ignored, which
  Go keeps and the agent would pass on to its tabs, where Ctrl-C would then stop
  nothing: `remote-agent` starts them through `env --default-signal`.
- `AllowTcpForwarding no` and `DisableForwarding` refuse streamlocal, and any
  authorized_keys `permitopen` refuses every streamlocal channel, while one naming a
  socket stops the key authenticating. `nixosModules.remote`'s assertion and
  `checks.remote`'s sshd follow this.
- A lingering user manager comes up beside home-manager's boot activation, which
  may link its units after the manager has looked for them, and whose
  `reloadSystemd` skips a manager that's still starting: on a first boot the
  units then exist and nothing starts them. `homeModules.remote` reloads
  and starts them itself.
- In `nix/qemu-android`'s cross set, `buildPackages.rustc` and a package's `cargoDeps` are
  built with the cross rustc, so with the NDK: using them in `nix/third-party` puts the NDK
  in its closure. `pkgsBuildBuild` has native ones. A `.tar.gz` also hides store paths from
  `allowedRequisites`, which is why that sits on the tree before it's packed.
- A user unit's `StateDirectory=foo`, with `~/.config/foo` there and no state
  directory yet, makes systemd link the state directory to the config directory
  (it takes that for systemd 253's layout): a home-manager config file doesn't go
  in a directory named like a unit's state directory.
- A NixOS test's guest sees the host's store through an overlay, but its Nix
  database registers only the system's closure: the garbage collection in the
  agent's prune after boot deletes the paths the test script runs. A test whose
  guest lives past that prune sets `pocketnix.guest.updates.keepGenerations = null`.
- udev deprecates `OWNER=` for a user that isn't a system one (it warns, then
  ignores it): give such a user a device node by an ACL (`RUN+=` `setfacl`), as
  the touch helper's event node does.
