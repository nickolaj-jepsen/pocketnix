#!/usr/bin/env bash
# run.sh [--api 34|36] [--qemu] [--vm-process] [--jobs|--jobs-own-process] [--watch] --debug-apk <apk> [--release-apk <apk>]: the first screen and the remote
# UI on an emulator, end to end, then everything it started stopped. API 34 has no AVF: flow.py, then
# release.py. API 36 has the feature, and no VM: flow_avf.py. --qemu, API 34 only, runs the local guest
# instead: its arm64 libraries, under the image's translation, in flow_qemu.py, then release_qemu.py.
# --vm-process does so in a process of its own, in flow_vmproc.py: after flow_qemu.py, or alone without --qemu.
# --jobs has Android start it for the guest's jobs, in flow_jobs.py: after those, or alone. --jobs-own-process does so in a process of its own.
# --watch, API 34 only and without the others, watches two machines in flow_watch.py, which runs their agents.
# Exits non-zero on a failed step.
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd)
api=34 debug="" release="" qemu="" vmproc="" jobs="" jobs_args=() watch=""
while [ $# -gt 0 ]; do
  case $1 in
    --api) api=$2; shift 2 ;;
    --qemu) qemu=1; shift ;;
    --vm-process) vmproc=1; shift ;;
    --jobs) jobs=1; shift ;;
    --jobs-own-process) jobs=1 jobs_args=(--own-process); shift ;;
    --watch) watch=1; shift ;;
    --debug-apk) debug=$(realpath "$2"); shift 2 ;;
    --release-apk) release=$(realpath "$2"); shift 2 ;;
    *) sed -n '2,9p' "$0" >&2; exit 2 ;;
  esac
done
[ -n "$debug" ] || { sed -n '2,9p' "$0" >&2; exit 2; }
# shellcheck disable=SC1091
. "$here/state.sh"
export POCKETNIX_EMU_STATE=$STATE
mkdir -p "$STATE/out"
cleanup() {
  adb emu kill >/dev/null 2>&1
  for _ in $(seq 20); do kill -0 "$(cat "$STATE/emulator.pid" 2>/dev/null)" 2>/dev/null || break; sleep 1; done
  bash "$here/machine.sh" stop
  adb kill-server >/dev/null 2>&1
  # It outlives the emulator, and only ours has our home.
  for p in $(pgrep netsimd); do grep -qz "ANDROID_USER_HOME=$ANDROID_USER_HOME" "/proc/$p/environ" 2>/dev/null && kill "$p"; done
  rm -rf "${STATE:?}/emu$api/avd" "${STATE:?}/emu$api/android"
}
bash "$here/boot.sh" "$api" || exit 1
# shellcheck disable=SC1091
. "$STATE/env.sh"
trap cleanup EXIT
# Before anything is installed: whatever else this server reached would be someone's phone.
[ "$(adb devices | awk 'NR > 1 && NF { print $1 }')" = "$ANDROID_SERIAL" ] || { echo "adb reaches more than the emulator:" >&2; adb devices >&2; exit 1; }
bash "$here/machine.sh" "$([ -n "$watch" ] && echo sshd || echo start)" || exit 1
if [ -n "$qemu$vmproc$jobs$watch" ]; then
  adb install --abi arm64-v8a "$debug" | tail -1
else
  adb install "$debug" | tail -1
fi
adb shell pm grant dev.nickolaj.pocketnix.debug android.permission.POST_NOTIFICATIONS
adb logcat -c
if [ "$api" = 36 ]; then
  python3 -I -B "$here/flow_avf.py" || exit 1
elif [ -n "$watch" ]; then
  repo=$(cd "$here/../.." && pwd)
  POCKETNIX_AGENT=$(nix build --no-link --print-out-paths "$repo#pocketnix")/bin/pocketnix-agent || exit 1
  POCKETNIX_REMOTE_AGENT=$(nix build --no-link --print-out-paths "$repo#pocketnix-remote")/bin/pocketnix-agent || exit 1
  export POCKETNIX_AGENT POCKETNIX_REMOTE_AGENT
  python3 -I -B "$here/flow_watch.py" || exit 1
else
  if [ -n "$qemu" ]; then
    python3 -I -B "$here/flow_qemu.py" || exit 1
  elif [ -z "$vmproc$jobs" ]; then
    python3 -I -B "$here/flow.py" || exit 1
  fi
  if [ -n "$vmproc" ]; then
    python3 -I -B "$here/flow_vmproc.py" || exit 1
  fi
  if [ -n "$jobs" ]; then
    python3 -I -B "$here/flow_jobs.py" "${jobs_args[@]}" || exit 1
  fi
  if [ -n "$release" ]; then
    ks=$STATE/throwaway.jks
    [ -f "$ks" ] || keytool -genkeypair -keystore "$ks" -storepass throwaway -keypass throwaway -alias a -keyalg RSA -keysize 2048 -validity 3650 -dname CN=throwaway >/dev/null 2>&1
    zipalign -f -p 4 "$release" "$STATE/aligned.apk" || exit 1
    apksigner sign --ks "$ks" --ks-pass pass:throwaway --out "$STATE/release.apk" "$STATE/aligned.apk" || exit 1
    adb install "$STATE/release.apk" | tail -1
    if [ -n "$qemu" ]; then
      python3 -I -B "$here/release_qemu.py" || exit 1
    else
      python3 -I -B "$here/release.py" || exit 1
    fi
  fi
fi
