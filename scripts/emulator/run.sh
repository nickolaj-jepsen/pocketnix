#!/usr/bin/env bash
# run.sh [--api 34|36] --debug-apk <apk> [--release-apk <apk>]: the remote UI on an emulator, end to
# end, then everything it started stopped. API 34 has no AVF: flow.py, then release.py. API 36 has
# the feature, and no VM: flow_avf.py. Exits non-zero on a failed step.
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd)
api=34 debug= release=
while [ $# -gt 0 ]; do
  case $1 in
    --api) api=$2; shift 2 ;;
    --debug-apk) debug=$(realpath "$2"); shift 2 ;;
    --release-apk) release=$(realpath "$2"); shift 2 ;;
    *) sed -n '2,4p' "$0" >&2; exit 2 ;;
  esac
done
[ -n "$debug" ] || { sed -n '2,4p' "$0" >&2; exit 2; }
export POCKETNIX_EMU_STATE=${POCKETNIX_EMU_STATE:-/tmp/pocketnix-emulator}
STATE=$POCKETNIX_EMU_STATE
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
bash "$here/machine.sh" start || exit 1
adb install "$debug" | tail -1
adb shell pm grant dev.nickolaj.pocketnix.debug android.permission.POST_NOTIFICATIONS
adb logcat -c
if [ "$api" = 36 ]; then
  python3 -I -B "$here/flow_avf.py" || exit 1
else
  python3 -I -B "$here/flow.py" || exit 1
  if [ -n "$release" ]; then
    ks=$STATE/throwaway.jks
    [ -f "$ks" ] || keytool -genkeypair -keystore "$ks" -storepass throwaway -keypass throwaway -alias a -keyalg RSA -keysize 2048 -validity 3650 -dname CN=throwaway >/dev/null 2>&1
    zipalign -f -p 4 "$release" "$STATE/aligned.apk" || exit 1
    apksigner sign --ks "$ks" --ks-pass pass:throwaway --out "$STATE/release.apk" "$STATE/aligned.apk" || exit 1
    adb install "$STATE/release.apk" | tail -1
    python3 -I -B "$here/release.py" || exit 1
  fi
fi
