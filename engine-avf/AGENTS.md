# Traps in `:engine-avf`

The repository's root `AGENTS.md` has the working rules and the traps
that cross directories.

## Traps (verified on a Pixel 8 Pro, GrapheneOS, Android 17)

- Raw VM configs need `bootloader` = `/apex/com.android.virt/etc/u-boot.bin`.
- virtmgr can't open files on FUSE (`/sdcard`): disk images live in app-private storage.
- The balloon needs `useAutoMemoryBalloon` in the custom-image config;
  virtmgr also requires `hypervisor.memory_reclaim.supported` (the Pixel 8
  Pro has it), and logs "Memory balloon not enabled" otherwise.
- The AVF API is `@SystemApi` and `VirtualMachineCustomImageConfig` is `@hide`:
  reach them by reflection with in-process HiddenApiBypass. Its
  `GpuConfig.Builder` takes boxed `Boolean`s on GrapheneOS 17, so a
  `boolean.class` lookup throws.
- A third-party VM gets the phone's GPU through gfxstream ,
  but the Pixel's android14-6.1 pKVM unmaps nothing from a running VM: deleting
  a memslot is EPERM, and a guest page stays on the host page it first
  faulted on. With crosvm's default per-blob memslots the first GPU context
  after boot works and every later one fails (crosvm: `ResourceUnmapBlob:
  ErrUnspec`, then `File exists`; the guest: `mmap64 failed with (Invalid
  argument)`). `fixed-blob-mapping=true` registers the window once,
  `system-blob=true` gives Vulkan memory the shm fd that needs (pKVM 6.1 also
  maps only swap-backed pages), and the guest's `vgpu_relinquish` drops the
  stale pages. GpuConfig has no field for either option; virtmgr pastes
  `backend` into `--gpu=` unchecked. android15-6.6 and later appear to
  restrict only protected VMs (read from kernel source, not tried on a device).
- crosvm and gfxstream log to logcat (tags `crosvm`, `GFXSTREAM`).
- zink refuses gfxstream: let `VK_EXT_robustness2` through the guest ICD's
  allowlist (Mesa 26.3 does) and `nullDescriptor` still reads false in the
  guest, though the Mali driver has it. `backend=virglrenderer` answers "No
  virgl contexts available on host", and adding `venus` panics crosvm's
  `v_gpu` thread (SIGABRT).
- Only the display *surface* handoff is sealed to `vmlauncher_app` (sepolicy),
  which is why the guest gets a render node but no scanout. GrapheneOS's own
  Terminal app is not a better reference: its `GraphicsManager` offers only
  Lavapipe (software) and Gfxstream, and `gfxstream_supported` is a device
  overlay. On the Pixel 8 Pro its GUI renders in software, while our app still
  gets a working gfxstream device.
- A guest `reboot` stops crosvm with `STOP_REASON_REBOOT`; the app must start the
  VM again then, and leave it stopped on `poweroff`.
- The Java config never sets several `VirtualMachineRawConfig` fields
  (`customMemoryBackingFiles`, `boostUclamp`), and no public or test API reaches them.
- crosvm maps app-made memory as guest RAM (`--file-backed-mapping …,ram`), as
  a memory region of its own: a virtio buffer across its edge kills the device
  ("invalid descriptor chain memory regions"), and u-boot's kernel load
  straddles a range at the top of RAM. Only all of RAM, from `0x8000_0000`,
  has no edge.
- AVF's sound device (`crosvm_vu_snd`, vhost-user) must map guest RAM, and
  sepolicy denies it the app's descriptor (`avc: denied { use }`): it dies and
  the VM with it. App-made guest RAM and the AVF speaker exclude each other.
- The balloon's free-page reporting fails on app-made (ashmem) guest RAM
  ("failed to handle the inflate balloon event … I/O error"), so with it the
  guest keeps the memory it touched. A memfd isn't a way out: sepolicy denies
  virtmgr the app's memfd (`avc: denied { read write } … /memfd:…`) and
  virtmgr dies, so `createVm` throws `DeadObjectException`, and so does every
  later start until the app's process restarts.
- Android 17's `MemoryLimiter` (`com.android.server.am`) sets `memory.high` and
  `memory.swap.max` on the app's process cgroup, which virtmgr and crosvm share,
  so all guest memory counts, on either RAM path. `/vendor/etc/memory-limiter-config.xml`
  holds the limits by RAM class: here 6 GiB while top, 3 GiB as a foreground
  service, and a cached process keeps its last value. A guest that touches past
  the limit with the app out of front seizes the phone: crosvm's RSS collapses,
  the kernel takes most cores and ssh dies while adb stays up, and bringing the
  app to the front recovers it in about 10 s. `system_server` logs `MemoryLimiter:
  onLimitExceeded`. By source, past memHigh plus swap the process is killed
  (`MemoryLimiter:AnonSwap`, in `ApplicationExitInfo`'s description; `LimiterKills`).
- `cmd activity memory-limiter` works from plain adb. `status` prints the limits.
  `manual <app pid> <MiB>` sets both files, though its help says percent, and
  `manual <pid> none` lifts nothing. `ignore <uid>` holds one uid until reboot
  and drops later limits, `manual` included by source, so raise the limit first;
  a process started after it has none. A 3300 MiB guest fill out of front, 4 GiB
  VM on crosvm's RAM: with the limit lifted it took 21 s with no stall, and at
  3072 MiB it stalled ssh after about 70 s at the limit, reclaim yielding 0.2 %,
  and ssh came back 1 s after raising the limit.
- The host refuses crosvm's own `sched_setattr` and `sched_setaffinity` for
  its vCPUs ("Failed to boost vcpu util", "Failed to set CPU affinity":
  EPERM), so `--host-cpu-topology`'s pinning and `boostUclamp` do nothing; the
  vCPUs run anywhere, often on little cores. The app can't reach crosvm's
  threads either.

## Traps (read in AOSP's release branches, not seen on a device)

- `com.android.virt` is `updatable: false` on every branch from 14 to 17, so an Android 14 phone has no
  custom image config however its other modules update: `avf.feature` says so.
- `VirtualMachine`'s console pipes live as long as the object and it keeps their far ends open, so a read never
  sees the end of a VM, its streams don't own their descriptors (closing them wakes nothing), and they're shared with
  the next `run`. The getters take the lock `run` holds, so they come before it.
- At 17 `CallbackTranslator.onDied` calls `handleStopped(reason, cid)`, its arguments swapped, and passes
  `onStopped` the untranslated reason, so it can bring `WATCHDOG_REBOOT` (17) and `HOST_SHUTDOWN` (18), and can come
  twice, from the death recipients as well.
- `onError` comes only from a payload's `notifyError` in the guest, so a custom image rarely sends it and nothing
  promises `onStopped` after it.
- `VirtualMachineException.getCode()` is in 16-qpr2 and 17. At 15 and 16, an incompatible config is only its message.
- The manager caches one `VirtualMachine` per name, with one callback slot from 15 to 16-qpr2, so a late stop of the
  VM before can reach the newest boot's callback: `AvfBoot` asks the status before it believes an end.
- From 16 `stop()` runs `dropVm`, so `getStatus` says stopped at once, whatever crosvm goes on doing: only `onStopped`
  confirms a stop. At 17 a guest's own stop doesn't run `dropVm`, by the swapped arguments above, and `checkStopped`
  passes all the same as `getState` says dead.
- `mMemoryManagementCallbacks` is decided when the `VirtualMachine` is built, from the stored config: in the first
  process after a guest-RAM launch, a crosvm-RAM launch has its balloon but no trim callbacks. At 16 only,
  `onTrimMemory` takes `mLock` on the main thread, so a hung `run` plus a trim is an ANR; 17 moved it to an executor.
- `isFeatureEnabled` is a binder call that spawns a virtmgr and needs `MANAGE_VIRTUAL_MACHINE`, so it's for a launch,
  not for `caps`. With networking compiled out it's false and virtmgr ignores `networkSupported` with a warning.
- The hidden-API policy hides a member by leaving it out of `getMethods`, not by throwing, so a failed exemption looks
  like an older AVF unless something says otherwise: `AvfInspection.membersVisible`.
- `Context.getSystemService(Class)` is final, and android.jar's returns null on a JVM: `ReflectivePlatform`
  takes a lookup.

## Traps (verified on x86_64 emulators, API 34, 35 and 36)

- None runs a VM, but the framework there is real, so `pocketnix doctor`'s `caps` answer checks the reflection's names:
  34 has no manager; 35 has `setNetworkSupported` on the outer builder, no balloon, sound or backing files, and its
  config's `build` says "Non-protected VMs are not supported on this device", which reaches `Failed`; 36 has it all.
- On API 36's image virtmgr aborts in its `main`, and the framework's first call waits on it for good: a hung platform
  call, as `LifecycleTimings.launchMs` is there for. `getCapabilities` is one, so `caps` and `pocketnix doctor` wait too.

