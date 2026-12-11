#!/usr/bin/env bash
# Stage this guest's own state in ~/pocketnix-backup: the user's home as one
# tar.zst, and configuration.nix as a plain file beside it. docs/recovery.md
# is the guide, including what the tar leaves out and how it leaves the phone.
set -eu
if (( $# > 1 )) || [[ $# == 1 && $1 != --home-only ]]; then
  echo 'usage: bash save.sh [--home-only]' >&2; exit 2
fi
# The archive may hold .ssh keys.
umask 077
stage=$HOME/pocketnix-backup
# Never overwrite a backup that may be the good one, and never leave half of
# one: a failed run removes what it made, and the folder must be moved first.
[ ! -e "$stage" ] ||
  { echo "$stage is already there: copy it off the phone, then move it aside and run this again" >&2; exit 1; }
mkdir "$stage"
ok=
trap '[ -n "$ok" ] || rm -rf "$stage"' EXIT
# A managed guest seeds configuration.nix world-readable; sudo only if you made it private.
if [[ $# == 0 ]] && ! cp /etc/nixos/configuration.nix "$stage/configuration.nix" 2>/dev/null; then
  # shellcheck disable=SC2024  # the redirect stays the user's, so the copy it writes is too
  sudo cat /etc/nixos/configuration.nix >"$stage/configuration.nix"
fi
# --one-file-system skips what is mounted inside the home: the Android shared
# folders, wherever hostFolders.mountPoint put them. Left out besides: the
# rebuildable cache, Android's default mount point, and this folder itself.
tar --zstd --one-file-system -C "$HOME" -cf "$stage/home.tar.zst" \
  --exclude=./.cache \
  --exclude=./Android \
  --exclude=./pocketnix-backup \
  .
ok=1
echo "staged $stage: copy the folder off the phone, and check the copy"
