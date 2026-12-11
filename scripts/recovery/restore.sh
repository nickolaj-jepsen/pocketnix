#!/usr/bin/env bash
# Put back what save.sh staged in ~/pocketnix-backup: configuration.nix, and
# the home from its tar, whole or just the members named. docs/recovery.md is
# the guide.
set -eu
# The home comes back as whoever runs this: as root it would write files it
# doesn't own, and a member that climbs out of the home could land anywhere.
[ "$(id -u)" -ne 0 ] ||
  { echo "run this as your user, not root: the home is restored as whoever runs it" >&2; exit 1; }
stage=$HOME/pocketnix-backup
config=yes
if [[ ${1-} == --home-only ]]; then config=no; shift; fi
[[ -f $stage/home.tar.zst && ( $config == no || -f $stage/configuration.nix ) ]] ||
  { echo "incomplete backup in $stage" >&2; exit 1; }
members=("$@")
[ ${#members[@]} -gt 0 ] || members=(.)
tar --zstd -C "$HOME" -xf "$stage/home.tar.zst" -- "${members[@]}"
if [[ $config == no ]]; then exit 0; fi
# The seed's own configuration.nix is in the store; the first one a restore
# replaces is kept beside it.
if [ -e /etc/nixos/configuration.nix ] && [ ! -e /etc/nixos/configuration.nix.before-restore ]; then
  sudo cp -a /etc/nixos/configuration.nix /etc/nixos/configuration.nix.before-restore
fi
# 0600: it may hold secrets, and the guest's rebuild reads it as root.
sudo install -m 0600 "$stage/configuration.nix" /etc/nixos/configuration.nix
echo "restored: tap Update in the app to apply configuration.nix"
