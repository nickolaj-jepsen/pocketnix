#!/usr/bin/env bash
# Boots an x86_64 google_apis emulator of API $1 (34, 36, 37.0, …) on its own adb server, and writes
# $STATE/env.sh for the rest to source. 34's and 37.2's have no virtualization_framework; 36's and 37.0's do.
set -euo pipefail
api=${1:?usage: boot.sh <api>}
repo=$(cd "$(dirname "$0")/../.." && pwd)
# shellcheck disable=SC1091
. "$(dirname "$0")/state.sh"
avd=$STATE/emu$api
# Another run on this machine takes other ports with these.
port=${POCKETNIX_EMU_PORT:-5694} adb_port=${POCKETNIX_EMU_ADB_PORT:-5098}
# The emulator wants the partition's size plus about 3 GB free beside the AVD.
data_size=${POCKETNIX_EMU_DATA_SIZE:-16G}
mkdir -p "$avd/logs"
expr='{repo, api}: let
  nixpkgs = (builtins.getFlake "git+file://${repo}").inputs.nixpkgs;
  pkgs = import nixpkgs { system = "x86_64-linux"; config = {android_sdk.accept_license = true; allowUnfree = true;}; };
  images = (pkgs.lib.importJSON "${nixpkgs}/pkgs/development/mobile/androidenv/repo.json").images;
  # Some releases, 37.1 for one, come with 16 KB pages only.
  type = if images.${api} or {} ? google_apis then "google_apis" else "google_apis_ps16k";
in [ (pkgs.androidenv.composeAndroidPackages { platformVersions = [api]; includeEmulator = true; includeSystemImages = true; systemImageTypes = [type]; abiVersions = ["x86_64"]; }).androidsdk pkgs.jdk21_headless ]'
built=$(nix build --no-link --print-out-paths --impure --expr "($expr) {repo = \"$repo\"; api = \"$api\";}" 2>"$avd/logs/nix-sdk.log")
sdk=$(grep -- '-androidsdk$' <<<"$built")/libexec/android-sdk
jdk=$(grep -- '-openjdk-' <<<"$built")
image=$(cd "$sdk" && echo system-images/android-"$api"/*/x86_64)
[ -d "$sdk/$image" ] || { echo "no x86_64 google_apis image of API $api: nixpkgs' androidenv/repo.json has the names" >&2; exit 1; }
pocketnix=$(nix build --no-link --print-out-paths "$repo#pocketnix-cli" 2>>"$avd/logs/nix-sdk.log")/bin/pocketnix
cat >"$STATE/env.sh" <<ENV
unset ADB_SERVER_SOCKET
export ANDROID_ADB_SERVER_PORT=$adb_port ADB_MDNS_AUTO_CONNECT=none ANDROID_SERIAL=emulator-$port
export ANDROID_SDK_ROOT=$sdk ANDROID_HOME=$sdk ANDROID_USER_HOME=$avd/android ANDROID_AVD_HOME=$avd/avd
export PATH=$sdk/platform-tools:$(ls -d "$sdk"/build-tools/* | tail -1):$jdk/bin:\$PATH
export POCKETNIX_BIN=$pocketnix POCKETNIX_EMU_STATE=$STATE
ENV
# shellcheck disable=SC1091
. "$STATE/env.sh"
if [ ! -f "$ANDROID_AVD_HOME/g$api.ini" ]; then
  mkdir -p "$ANDROID_AVD_HOME/g$api.avd" "$ANDROID_USER_HOME"
  printf 'avd.ini.encoding=UTF-8\npath=%s\ntarget=android-%s\n' "$ANDROID_AVD_HOME/g$api.avd" "$api" >"$ANDROID_AVD_HOME/g$api.ini"
  cat >"$ANDROID_AVD_HOME/g$api.avd/config.ini" <<CFG
avd.ini.encoding=UTF-8
PlayStore.enabled=no
abi.type=x86_64
hw.cpu.arch=x86_64
hw.cpu.ncore=4
hw.ramSize=4096
hw.lcd.width=1080
hw.lcd.height=2400
hw.lcd.density=420
hw.keyboard=yes
hw.gpu.enabled=yes
hw.gpu.mode=swiftshader_indirect
disk.dataPartition.size=$data_size
image.sysdir.1=$image/
tag.id=$(basename "$(dirname "$image")")
CFG
fi
# Only the emulator's: a server left to scan USB would contend for a plugged-in phone.
adb --one-device "$ANDROID_SERIAL" start-server >/dev/null 2>&1
# netsimd's discovery file (netsim.ini) lives in TMPDIR, so a private one keeps another emulator
# on this machine from attaching to this run's netsimd, which outlives the emulator.
rm -rf "$avd/tmp"
mkdir -p "$avd/tmp"
(unset LD_LIBRARY_PATH; export TMPDIR=$avd/tmp; exec "$sdk/emulator/emulator" -avd "g$api" -port $port -no-window -no-audio -no-boot-anim -no-snapshot -gpu swiftshader_indirect) >"$avd/logs/emulator.log" 2>&1 &
echo $! >"$STATE/emulator.pid"
end=$(($(date +%s) + 240))
until [ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ]; do
  [ "$(date +%s)" -lt "$end" ] || { echo "not booted: $avd/logs/emulator.log" >&2; exit 1; }
  kill -0 "$(cat "$STATE/emulator.pid")" 2>/dev/null || { echo "the emulator exited: $avd/logs/emulator.log" >&2; exit 1; }
  sleep 2
done
adb shell pm list features >"$avd/logs/features.txt"
echo "virtualization_framework: $(grep -c virtualization_framework "$avd/logs/features.txt" || true)"
for s in window_animation_scale transition_animation_scale animator_duration_scale; do adb shell settings put global "$s" 0; done
# Android's own hint covers the app the first time it hides the status bar.
adb shell settings put secure immersive_mode_confirmations confirmed
adb shell input keyevent 82 || true
