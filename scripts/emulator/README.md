# Emulator runs of the remote UI

`run.sh` drives the real UI on an Android emulator against a throwaway sshd and
`nix run .#remote-agent`: `docs/development.md`, "The remote UI on an emulator".
`run.sh -h` lists its arguments. They run as this user on high loopback ports, with
keys of their own under the state directory, and never touch `~/.ssh` or a phone.
