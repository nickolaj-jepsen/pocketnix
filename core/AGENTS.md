# Traps in `:core`

The repository's root `AGENTS.md` has the working rules and the traps
that cross directories; `engine-avf/AGENTS.md` the ones around the VM.

## Traps (verified on a Pixel 8 Pro, GrapheneOS, Android 17)

- An app can't `FIONREAD` a vsock fd, so `available()` on its stream throws,
  and a `BufferedInputStream` calls it after every short read: big PTY output
  and forwards died. `AgentDialer.open`'s buffer hides it; TCP tests can't catch it.
- `SharedMemory.create` takes an `Int` size and hides its descriptor; the
  NDK's `ASharedMemory_create` takes a `size_t`.
- The app's vsock fds carry virtmgr's label
  (`untrusted_app_all_virtualizationmanager`), and sepolicy denies the app
  `setopt` and `shutdown` on them: `SO_VM_SOCKETS_BUFFER_SIZE` can't be
  raised, so every stream keeps the kernel's 256 KiB window.
