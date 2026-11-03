# Traps in `:engine-qemu`

The repository's root `AGENTS.md` has the working rules and the traps
that cross directories. The executables are built by `nix/qemu-android`.

## Traps (verified on a Pixel 8 Pro, GrapheneOS, Android 17)

- SELinux refuses an app `open` on its own memfd (`appdomain_tmpfs`), so a
  memory backend's `mem-path=/proc/self/fd/N` only works through
  `memfd-dup.patch`, which dups the inherited descriptor instead.
- `PR_SET_PDEATHSIG` follows the forking thread, not the process: fork from a
  thread that lives as long as the VM.

## Traps (verified on the desktop)

- `useLegacyPackaging` (in `:app`, which decides extraction for the whole APK)
  sets `extractNativeLibs`, and every native library is then compressed in the
  APK and extracted at install. Without it nativeLibraryDir has nothing to exec.
- The binary has no blobs, and its compiled-in data dir is a store path: firmware
  needs a full path on the command line. `virtio-net-pci` has no default ROM,
  so `romfile=` isn't needed, but the board's default NIC still appears unless
  the command line says `-nic none`.
- `vhost-device-vsock` doesn't exit when QEMU does.
- slirp reads the host's resolver only from `$SLIRP_RESOLV_CONF`
  (`nix/qemu-android/slirp-resolv-conf.nix`), and the desktop's nixpkgs QEMU
  doesn't have that patch.
