#!/usr/bin/env bash
# CI only: makes <dir> a file:// binary cache of just <path>... and what they need, for actions/cache to
# save. Paths that aren't built are left out. Prints `key=<hash of the paths>` to the step's outputs, or
# nothing when there is nothing to keep.
set -euo pipefail

dir=${1:?usage: ci-keep.sh <dir> <path>...}
shift
[ "${CI:-}" = true ] || { echo "ci-keep.sh empties $dir: CI only" >&2; exit 2; }

paths=()
for path in "$@"; do
  if nix path-info "$path" >/dev/null 2>&1; then paths+=("$path"); fi
done
# The Nix daemon, as root, made directories in it when it read it as a substituter.
sudo rm -rf "$dir"
mkdir -p "$dir"
[ ${#paths[@]} -gt 0 ] || { echo "nothing to keep in $dir"; exit 0; }

nix copy --to "file://$dir?compression=zstd" "${paths[@]}"
du -sh "$dir"
echo "key=$(printf '%s\n' "${paths[@]}" | sort | sha256sum | cut -c1-32)" >> "$GITHUB_OUTPUT"
