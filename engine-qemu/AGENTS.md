# Traps in `:engine-qemu`

The repository's root `AGENTS.md` has the working rules and the traps
that cross directories. The executables are built by `nix/qemu-android`.

## Traps (verified on a Pixel 8 Pro, GrapheneOS, Android 17)

- SELinux refuses an app `open` on its own memfd (`appdomain_tmpfs`), so a
  memory backend's `mem-path=/proc/self/fd/N` only works through
  `memfd-dup.patch`, which dups the inherited descriptor instead.
- `PR_SET_PDEATHSIG` follows the forking thread, not the process: fork from a
  thread that lives as long as the VM.
- More vCPUs boot slower, not faster: the agent answered about 130 s after the
  launch at `-smp 1`, 178 s at 2, and not within 500 s at 4, all with the app as
  top activity, and two vCPUs ran two guest loops no faster than one. Behind
  (cpuset `foreground`, no big core) `-smp 1` took 298 s. So one vCPU, whatever
  the `cpus` knob says.
- `/proc/net/*` is denied under `run-as` and readable from plain `adb shell`,
  while a child's `/proc/<pid>/fd` is the other way round.

## Traps (verified on the desktop)

- `useLegacyPackaging` (in `:app`, which decides extraction for the whole APK)
  sets `extractNativeLibs`, and every native library is then compressed in the
  APK and extracted at install. Without it nativeLibraryDir has nothing to exec.
- edk2 owns the virt board's PL031 and marks it `disabled` in the device tree it passes on, and
  the AVF kernel has no EFI RTC driver, so the guest has no RTC: its clock starts at systemd's
  built-in epoch, months back, until NTP steps it, and everything stamped before then keeps the
  old date (a generation "switched 231d ago"). `systemd.clock_usec` on the kernel command line
  starts it at the launch. PID 1 applies it again after the switch to the real root, so it
  runs behind by that much until NTP; `rd.systemd.clock_usec` isn't honoured at all.
- `login`'s own 60 s timeout (`LOGIN_TIMEOUT`) runs while pam_systemd waits on the session scope,
  which is ordered after `systemd-user-sessions`, and a home-manager service holds that for
  minutes under TCG. The login ends, the scope then fails with `resources` ("No PIDs left to
  attach"), the guest reads `degraded`, and `serial-getty@hvc0` (`Restart=no` here) never comes
  back, so hvc0 has no login. A credential on the kernel command line drops in the order and a
  restart, on any existing disk and for QEMU only. Credentials over SMBIOS itself don't arrive:
  only what `kernel-cmdline-extra` passes does.
- The API 34 google_apis x86_64 image translates arm64, executables included, so QEMU runs on
  it under `adb install --abi arm64-v8a`: the firmware and the kernel come up, and the first
  boot's udev outlasts the 10 min device timeouts into emergency mode. `scripts/emulator/run.sh --qemu`.
- The binary has no blobs, and its compiled-in data dir is a store path: firmware
  needs a full path on the command line. `virtio-net-pci` has no default ROM,
  so `romfile=` isn't needed, but the board's default NIC still appears unless
  the command line says `-nic none`.
- `vhost-device-vsock` doesn't exit when QEMU does.
- The image's device timeouts are too short for TCG (emergency mode on the
  phone), and the image is AVF's too: `-smbios type=11` hands systemd-boot
  `io.systemd.boot.kernel-cmdline-extra`, which works on any existing disk, under
  edk2 and with Secure Boot off.
- A socketpair chardev leaves only vhost-device-vsock's two sockets with a name,
  so their directory's mode is what keeps other apps off them.
- slirp reads the host's resolver only from `$SLIRP_RESOLV_CONF`
  (`nix/qemu-android/slirp-resolv-conf.nix`), and the desktop's nixpkgs QEMU
  doesn't have that patch.
