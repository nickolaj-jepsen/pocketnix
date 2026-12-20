# shellcheck shell=bash
# Sourced: sets STATE, the directory holding what the scripts source and run with. Under /tmp its
# path is guessable, so it's made private here, and one that isn't already ours stops the run.
STATE=${POCKETNIX_EMU_STATE:-/tmp/pocketnix-emulator}
mkdir -p "$STATE" && chmod 700 "$STATE"
if [ -L "$STATE" ] || [ ! -O "$STATE" ] || [ "$(stat -c %a "$STATE")" != 700 ]; then
  echo "$STATE must be a directory of this user's, mode 0700" >&2
  exit 1
fi
