# Traps in `:engine-remote`

The repository's root `AGENTS.md` has the working rules and the traps
that cross directories.

## Traps (read from the sources: sshj 0.41.2, AOSP's Conscrypt)

- As of November 2026, Android's Conscrypt has no Ed25519 in any release through AOSP's
  `main`, though upstream's `master` does and Conscrypt is a Mainline module, so this
  will age; the Keystore's `Signature` takes only its own keys, so without BouncyCastle a host's
  `ssh-ed25519` key can't even be read. A desktop JVM has it, so JVM tests can't catch
  this. `KeyFactory.X25519` is an alias from Android 15 only.
- sshj's own BouncyCastle registration finds the platform's cut-down `BC` under
  that name on Android, then pins every algorithm to it. `SshCrypto` registers only
  the algorithms the platform lacks, and R8 keeps their classes by name in
  `consumer-rules.pro`.
- sshj's `ChannelInputStream.receive` throws on data after a local `eof()`, and
  the reader thread's exception kills the whole connection, so `DirectStreamLocalChannel`
  drops what crosses a close.
- `ChannelOutputStream` buffers until `flush`, and holds its monitor while waiting
  for the remote window; the reader thread takes that monitor when a channel ends,
  stalling every channel on the connection. `Window.Remote` also gives up after the
  connection's timeout, which a slow reader on the other side can outlast. So
  `awaitRoom` waits outside it and writes only what fits.
- `AbstractChannel.close` writes to the socket and then waits for the machine's answer,
  and the app closes streams on the main thread: it runs on `ssh-close`, and the
  stream's `close` only ends the reader locally.

## Traps (verified on the desktop)

- A blank socket path's question is an exec on the machine, whose login shell may hang
  or flood it, as may a forced `command=`. `SshDialer.askSocket` bounds its size and time, and
  a failed question ends the engine or the watch, so it's asked once per Connect; stderr, which nothing
  reads, shares the channel's window, so a flood there ends at the deadline. Without a pty
  nothing signals a stuck exec when the session closes: it gets a kill, which sshd refuses to
  send to a forced command.

- `AllowTcpForwarding no` or `DisableForwarding yes` refuse streamlocal even with
  `AllowStreamLocalForwarding yes`, and any TCP-only `permitopen` refuses every socket.
