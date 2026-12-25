#!/usr/bin/env bash
# video.sh [--api <api>] [--apk <debug apk>] [--state <dir>] [--knob <id>=<value>]… [--no-desktop] [--keep | -- <command>…]
# The video harness: the debug app on an x86_64 emulator, API 36's unless told, over TCP to a desktop VM
# (video-guest.nix) running this checkout's agent, compositor, video bridge and sway.
# By default it opens the Desktop, taps a wev window there and prints PASS or FAIL with the counts.
# --keep brings it all up and holds it until signalled; with a command, it runs the command against
# it. Either way --knob values are set and the Desktop opened first (not with --no-desktop), and
# $STATE/env.sh is what the command gets. Everything it started is stopped on exit, which is
# non-zero on a failed step. One run at a time on this machine: a second waits for the first.
set -uo pipefail
# Its precedence over ANDROID_ADB_SERVER_PORT would send every adb call to the caller's server.
unset ADB_SERVER_SOCKET
from=$PWD
here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../.." && pwd)
usage() { sed -n '2,9p' "$0" | sed 's/^# \{0,1\}//' >&2; exit 2; }

api=36 apk="" state=$repo/build/video-harness keep="" desktop=1 knobs=() cmd=()
while [ $# -gt 0 ]; do
  case $1 in
    --api) api=$2; shift 2 ;;
    --apk) apk=$(realpath "$2"); shift 2 ;;
    --state) state=$(realpath -m "$2"); shift 2 ;;
    --knob) knobs+=("$2"); shift 2 ;;
    --no-desktop) desktop=; shift ;;
    --keep) keep=1; shift ;;
    --) shift; cmd=("$@"); break ;;
    *) usage ;;
  esac
done
case $state in *[[:space:]]*) echo "--state must not contain whitespace: $state" >&2; exit 2 ;; esac
[ -z "$keep" ] || [ ${#cmd[@]} = 0 ] || usage
[ -n "$desktop" ] || [ -n "$keep" ] || [ ${#cmd[@]} -gt 0 ] || usage

# Fixed, as the lock makes this run the only one; boot.sh's and run.sh's own are elsewhere.
console_port=5704 adb_port=5108 agent_port=9131 ssh_port=9132
pkg=dev.nickolaj.pocketnix.debug
log=$state/logs

t0=$(date +%s)
current=setup
step() { current=$1; printf '== [%3ss] %s\n' "$(($(date +%s) - t0))" "$1"; }
fail() {
  printf 'FAILED at [%ss] step "%s": %s\n' "$(($(date +%s) - t0))" "$current" "$*" >&2
  [ -z "${unit:-}" ] || evidence
  exit 1
}
# until_ok <seconds> <cmd…>: reruns cmd every second until it succeeds; 1 on timeout.
until_ok() {
  local end=$(($(date +%s) + $1))
  shift
  until "$@" >/dev/null 2>&1; do
    [ "$(date +%s)" -lt "$end" ] || return 1
    sleep 1
  done
}

# The lock comes before anything touches $state: a run that waits must leave the live run's files alone.
# No /tmp fallback: another uid could pre-create and hold the lock there.
[[ ${XDG_RUNTIME_DIR:-} == /* ]] || { echo "video.sh: XDG_RUNTIME_DIR isn't set; a login session sets it" >&2; exit 1; }
lock=$XDG_RUNTIME_DIR/pocketnix-video-harness.lock
exec 9>>"$lock"
if ! flock -n 9; then
  step "wait for the run holding $lock"
  flock 9
fi
t0=$(date +%s)
# An existing directory keeps its mode, so a loose one is refused, not repaired.
# shellcheck disable=SC2174
mkdir -p -m 700 "$state"
# A run that didn't pass keeps its logs, one generation, through the passes after it.
if [ -d "$log" ] && ! grep -qx PASS "$log/result" 2>/dev/null; then
  rm -rf "$log.failed"
  mv "$log" "$log.failed"
fi
rm -rf "$log" "$state/ready" "$state/env.sh" "$state/emulator.pid"
mkdir -p "$log"
cd "$state" || exit 1

step "build the APK and the guest"
if [ -z "$apk" ]; then
  (cd "$repo" && nix run .#gradle -- :app:assembleDebug --console=plain) >"$log/gradle.log" 2>&1 ||
    fail "assembleDebug: $log/gradle.log"
  apk=$repo/app/build/outputs/apk/debug/app-debug.apk
fi
[ -f "$apk" ] || fail "no such APK: $apk"
built=$(nix build --builders '' --no-link --print-out-paths --impure --expr \
  "(import $here/video-guest.nix) {repo = \"$repo\"; agentPort = $agent_port; sshPort = $ssh_port;}" 2>"$log/nix-guest.log") ||
  fail "guest build: $log/nix-guest.log"
vm=$(grep -- '-nixos-vm$' <<<"$built")
ssh_bin=$(grep -- '-openssh-[0-9.p]*$' <<<"$built")/bin
jq=$(grep -- '-jq-.*-bin$' <<<"$built")/bin/jq
user=$(cat "$(grep -- '-pocketnix-harness-user$' <<<"$built")")

# Every process this run starts carries it, so teardown finds them all, netsimd included.
run=$state:$$:$t0
emu_pid="" vm_pid="" hold_pid=""
teardown() {
  local rc=$?
  trap - EXIT INT TERM HUP
  [ -z "$hold_pid" ] || kill "$hold_pid" 2>/dev/null
  # shellcheck disable=SC1091
  [ ! -f "$state/env.sh" ] || . "$state/env.sh"
  if [ -n "$emu_pid" ] && [ -n "${POCKETNIX_BIN:-}" ]; then
    timeout 30 "$POCKETNIX_BIN" control logcat >"$log/logcat.txt" 2>&1
    adb emu kill >/dev/null 2>&1
    for _ in $(seq 30); do kill -0 "$emu_pid" 2>/dev/null || break; sleep 1; done
    adb kill-server >/dev/null 2>&1
  fi
  [ -z "$vm_pid" ] || kill "$vm_pid" 2>/dev/null
  for _ in $(seq 20); do [ -n "$vm_pid" ] && kill -0 "$vm_pid" 2>/dev/null || break; sleep 1; done
  local p left=
  for p in /proc/[0-9]*; do
    grep -qzxF "POCKETNIX_HARNESS_RUN=$run" "$p/environ" 2>/dev/null && kill -9 "${p#/proc/}" 2>/dev/null && left+=" ${p#/proc/}"
  done
  [ -z "$left" ] || echo "killed what outlived teardown:$left" >&2
  rm -rf "${state:?}/emu$api/avd" "${state:?}/emu$api/android" "${state:?}/emu$api/tmp" "${state:?}/vm" "$state/ready"
  if [ "$rc" = 0 ]; then
    echo PASS >"$log/result"
    printf '== [%ss] PASS (logs: %s)\n' "$(($(date +%s) - t0))" "$log"
  else
    echo FAIL >"$log/result"
    printf '== [%ss] FAIL in step "%s" (logs: %s)\n' "$(($(date +%s) - t0))" "$current" "$log"
  fi
  exit "$rc"
}
trap teardown EXIT
trap 'exit 130' INT TERM HUP

for p in $console_port $((console_port + 1)) $adb_port $agent_port $ssh_port; do
  [ -z "$(ss -Hltn "sport = :$p")" ] || fail "port $p is taken: $(ss -Hltnp "sport = :$p" | tr -s ' ')"
done

step "start the guest (127.0.0.1:$agent_port agent, :$ssh_port ssh)"
rm -rf "$state/vm"
mkdir -p "$state/vm/shared" "$state/vm/tmp"
"$ssh_bin/ssh-keygen" -q -t ed25519 -N '' -f "$state/vm/key" || fail ssh-keygen
cp "$state/vm/key.pub" "$state/vm/shared/authorized_keys"
cat >"$state/ssh_config" <<CFG
Host guest guest-root
  HostName 127.0.0.1
  Port $ssh_port
  IdentityFile $state/vm/key
  IdentitiesOnly yes
  StrictHostKeyChecking no
  UserKnownHostsFile /dev/null
  LogLevel ERROR
  BatchMode yes
  ConnectTimeout 5
Host guest
  User $user
Host guest-root
  User root
CFG
(
  unset LD_LIBRARY_PATH
  export POCKETNIX_HARNESS_RUN=$run NIX_DISK_IMAGE=$state/vm/disk.qcow2 SHARED_DIR=$state/vm/shared
  export TMPDIR=$state/vm/tmp USE_TMPDIR=1
  exec "$vm"/bin/run-*-vm </dev/null 9>&-
) >"$log/vm.log" 2>&1 &
vm_pid=$!

step "boot the API $api emulator (emulator-$console_port, adb server $adb_port)"
POCKETNIX_HARNESS_RUN=$run POCKETNIX_EMU_STATE=$state POCKETNIX_EMU_DATA_SIZE=6G POCKETNIX_EMU_PORT=$console_port POCKETNIX_EMU_ADB_PORT=$adb_port \
  bash "$here/boot.sh" "$api" >"$log/boot.log" 2>&1 9>&-
boot_rc=$?
emu_pid=$(cat "$state/emulator.pid" 2>/dev/null)
[ "$boot_rc" = 0 ] || fail "boot.sh: $log/boot.log, $state/emu$api/logs/emulator.log"
# shellcheck disable=SC1091
. "$state/env.sh"
others=$(adb devices | tail -n +2 | grep -v "^$ANDROID_SERIAL" | grep . || true)
[ -z "$others" ] || fail "devices other than the emulator on adb port $adb_port: $others"
ctl() { "$POCKETNIX_BIN" control "$@"; }
emu_alive() { kill -0 "$emu_pid" 2>/dev/null || fail "the emulator died, which is no result: rerun ($state/emu$api/logs/emulator.log)"; }

step "wait for the guest"
guest_up() {
  kill -0 "$vm_pid" &&
    "$ssh_bin/ssh" -F "$state/ssh_config" guest-root systemctl is-active pocketnix-agent.service &&
    "$ssh_bin/ssh" -F "$state/ssh_config" guest systemctl --user is-active pocketnix-video.socket
}
until_ok 240 guest_up || fail "the guest isn't up: $log/vm.log"

mkdir -p "$state/bin"
cat >"$state/bin/guest" <<SH
#!/usr/bin/env bash
# guest <shell line>: runs it in the guest as the session user ($user).
exec "$ssh_bin/ssh" -F "$state/ssh_config" guest "\$@"
SH
cat >"$state/bin/guest-root" <<SH
#!/usr/bin/env bash
# guest-root <shell line>: runs it in the guest as root.
exec "$ssh_bin/ssh" -F "$state/ssh_config" guest-root "\$@"
SH
cat >"$state/bin/guest-client" <<SH
#!/usr/bin/env bash
# guest-client [--video] <name> <command>…: starts the command as the session user in a user unit
# of its own, named afresh each time (a reused name replays the old unit's journal), and prints the
# unit's name. Its output is line-buffered into the journal (guest-journal). It gets the session's
# Wayland display, or with --video the video desktop's.
set -euo pipefail
video=
[ "\${1:-}" != --video ] || { video=1; shift; }
[ \$# -ge 2 ] || { sed -n '2,6p' "\$0" >&2; exit 2; }
unit=harness-\$1-\$(date +%s%N)
shift
display=
[ -z "\$video" ] || display='-E WAYLAND_DISPLAY=\$(sed -n "s/^WAYLAND_DISPLAY=//p" "\$XDG_RUNTIME_DIR/pocketnix-desktop/env")'
"$ssh_bin/ssh" -F "$state/ssh_config" guest "systemd-run --user --quiet --collect --unit=\$unit -E PATH=\\\$PATH \$display stdbuf -oL\$(printf ' %q' "\$@")"
echo "\$unit"
SH
cat >"$state/bin/guest-journal" <<SH
#!/usr/bin/env bash
# guest-journal <unit> [<journalctl flag>…]: a unit's messages in the session user's journal.
set -euo pipefail
unit=\$(printf '%q' "\$1")
shift
flags=
[ \$# = 0 ] || flags=\$(printf ' %q' "\$@")
exec "$ssh_bin/ssh" -F "$state/ssh_config" guest "journalctl --user --no-pager -o cat -u \$unit\$flags"
SH
chmod +x "$state/bin"/*
cat >>"$state/env.sh" <<ENV
export PATH=$state/bin:$(dirname "$POCKETNIX_BIN"):\$PATH
export POCKETNIX_HARNESS_STATE=$state POCKETNIX_HARNESS_SSH="$ssh_bin/ssh -F $state/ssh_config guest"
ENV
# shellcheck disable=SC1091
. "$state/env.sh"

step "install the debug APK"
emu_alive
adb install "$apk" >"$log/install.log" 2>&1 || fail "$(grep -m1 -i failure "$log/install.log" || echo "$log/install.log")"
adb shell pm grant "$pkg" android.permission.POST_NOTIFICATIONS

step "start over tcp 10.0.2.2:$agent_port, wait for phase=Running"
adb shell am start -n "$pkg/dev.nickolaj.pocketnix.ControlActivity" -a dev.nickolaj.pocketnix.action.START \
  --es tcp "10.0.2.2:$agent_port" >"$log/start.log" 2>&1 || fail "am start: $log/start.log"
running() { grep -q 'phase=Running' <<<"$(ctl dump --lines 1)"; }
until_ok 120 running || fail "not Running: $(ctl dump --lines 1 2>&1 | head -1)"
adb shell am start -n "$pkg/dev.nickolaj.pocketnix.MainActivity" >>"$log/start.log" 2>&1
for k in "${knobs[@]}"; do
  ctl knob "${k%%=*}" "${k#*=}" >/dev/null || fail "knob $k"
done

decoded() { ctl stats | "$jq" '[.. | objects | .videoDecoded? // empty] | first // 0'; }
if [ -n "$desktop" ]; then
  step "open the Desktop"
  emu_alive
  ctl knob gui.backend video >/dev/null || fail "knob gui.backend video"
  until_ok 30 ctl menu --main Desktop || fail "menu --main Desktop: $(ctl menu --main 2>&1 | tr '\n' ' ')"
  gui_up() { grep -q '^gui connected=true ready=true' <<<"$(ctl dump)"; }
  until_ok 60 gui_up || fail "no GUI: $(ctl dump | grep '^gui' | head -3 | tr '\n' ' ')"
  shown() { [ "$(decoded)" -gt 0 ]; }
  until_ok 60 shown || fail "no frame decoded: $(ctl stats | cut -c1-300)"
fi

if [ -n "$keep" ] || [ ${#cmd[@]} -gt 0 ]; then
  current="caller"
  touch "$state/ready"
  echo "== up: . $state/env.sh (guest, guest-root, guest-client, guest-journal, pocketnix, adb on PATH)"
  if [ -n "$keep" ]; then
    echo "== held until this process ($$) is signalled"
    trap 'exit 0' INT TERM HUP
    sleep infinity 9>&- &
    hold_pid=$!
    wait "$hold_pid"
    exit 0
  fi
  cd "$from" && "${cmd[@]}" 9>&-
  exit $?
fi

# What each layer saw of a tap, into the logs: called by fail once wev is started.
evidence() {
  guest-journal "$unit" >"$log/wev.log" 2>&1
  guest "journalctl --user --no-pager -o short-monotonic -u pocketnix-video.service" >"$log/bridge.log" 2>&1
  guest "journalctl --user --no-pager -o short-monotonic -u pocketnix-desktop.service" >"$log/desktop.log" 2>&1
  # swaymsg is beside the desktop's sway, which isn't on the session's PATH.
  local swaymsg='SWAYSOCK=$XDG_RUNTIME_DIR/pocketnix-desktop/sway.sock $(dirname "$(readlink /proc/$(systemctl --user show -p MainPID --value pocketnix-desktop.service)/exe)")/swaymsg -r'
  guest "$swaymsg -t get_inputs" >"$log/sway-inputs.json" 2>&1
  guest "$swaymsg -t get_tree" >"$log/sway-tree.json" 2>&1
  guest-root "cat /proc/bus/input/devices" >"$log/input-devices.txt" 2>&1
  ctl dump >"$log/control-dump.txt" 2>&1
  ctl stats >"$log/stats.json" 2>&1
  adb shell dumpsys window | grep -E 'mCurrentFocus|mFocusedApp' >"$log/focus.txt" 2>&1
  echo "evidence saved in $log" >&2
}

step "start wev on the desktop"
emu_alive
before=$(decoded)
unit=$(guest-client --video wev wev) || fail "guest-client wev"
mapped() { grep -q 'xdg_toplevel\] configure' <<<"$(guest-journal "$unit")"; }
until_ok 30 mapped || fail "wev never mapped: $(guest-journal "$unit" | tail -5 | tr '\n' ' ')"
# The app has decoded frames since wev mapped; any window's frame counts, not wev's alone.
drawn() { [ "$(decoded)" -gt "$((before + 1))" ]; }
until_ok 30 drawn || fail "no frame after wev mapped: $(decoded) decoded"

step "tap the middle of the screen"
read -r w h < <(adb shell wm size | sed -n 's/^Physical size: \([0-9]*\)x\([0-9]*\).*/\1 \2/p')
adb shell input tap $((w / 2)) $((h / 2))
# Touch is the default input mode when the bridge's Hello answer says touch, so a pointer press would mean it fell back.
tapped() { grep -qE 'wl_touch\] down' <<<"$(guest-journal "$unit")"; }
until_ok 20 tapped || fail "no press in wev: $(guest-journal "$unit" | grep -E 'wl_pointer|wl_touch' | tail -3 | tr '\n' ' ')"
guest-journal "$unit" >"$log/wev.log"
frames=$(decoded)
echo "decoded frames: $frames"
echo "wev: $(grep -cE 'wl_pointer\]|wl_touch\]' "$log/wev.log") pointer or touch events, $(grep -E 'wl_touch\] down' "$log/wev.log" | head -1)"
ctl stats >"$log/stats.json"
