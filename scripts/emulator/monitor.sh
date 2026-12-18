#!/usr/bin/env bash
# scripts/emulator/video.sh --no-desktop -- scripts/emulator/monitor.sh
# "Show on monitor" on the video harness's emulator, whose monitor is an overlay display: the window
# takes the monitor's size, the phone is its trackpad and keyboard, Home leaves it there, and
# unplugging brings it back. Prints PASS for each step, and exits 1 with what it saw at the first
# that fails. The overlay is drawn over the top of the phone's own screen and takes touches there,
# so every gesture is in the lower half.
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd)
: "${POCKETNIX_HARNESS_STATE:?run it through video.sh}"
overlay=overlay_display_devices
unit=

# until_ok <seconds> <cmd…>: reruns cmd every second until it succeeds; 1 on timeout.
until_ok() {
  local end=$(($(date +%s) + $1))
  shift
  until "$@" >/dev/null 2>&1; do
    [ "$(date +%s)" -lt "$end" ] || return 1
    sleep 1
  done
}
pass() { echo "PASS $1"; }
fail() {
  echo "FAILED: $*" >&2
  window >&2
  [ -z "$unit" ] || guest-journal "$unit" | tail -20 >&2
  exit 1
}
unplug() { adb shell settings delete global "$overlay" >/dev/null 2>&1; }
trap unplug EXIT

# The dump's line for wev's window, its id, and one of its fields' values.
window() { pocketnix control dump --lines 1 | grep -E '^gui window [0-9]+ .*wev'; }
id() { window | sed -nE 's/^gui window ([0-9]+) .*/\1/p'; }
sent() { window | sed -nE 's/.* sent=(WindowState\([^)]*\)).*/\1/p'; }
size() { sent | grep -oE 'width=[0-9]+, height=[0-9]+, scale=[0-9.]+'; }
monitor() { window | sed -nE 's/.* monitor=([^ ]+) .*/\1/p'; }
wev_log() { guest-journal "$unit"; }
# seen <regexp>: wev logged it since the last mark.
marked=0
mark() { marked=$(wev_log | wc -l); }
seen() { wev_log | tail -n "+$((marked + 1))" | grep -E "$1"; }
tap_text() { python3 -I -B -c 'import sys; sys.path.insert(0, sys.argv[1]); import ui; ui.tap(sys.argv[2])' "$here" "$1"; }

unit=$(guest-client wev wev) || fail "guest-client wev"
shown() { size | grep -qvE '(width|height)=0,'; }
until_ok 60 shown || fail "wev has no window"
window_id=$(id) before=$(size)
task() { adb shell dumpsys activity activities | grep -oE "GuiWindowActivity[^ ]* t[0-9]+" | head -1 | grep -oE '[0-9]+$'; }
task_id=$(task)
[ -n "$task_id" ] || fail "no task shows the window"
read -r w h < <(adb shell wm size | sed -n 's/^Physical size: \([0-9]*\)x\([0-9]*\).*/\1 \2/p')

# An overlay takes no refresh rate.
mark
adb shell settings put global "$overlay" '1920x1080/320,gravity_top_left' || fail "no overlay display"
plugged() { adb shell dumpsys display | grep -E 'mDisplayId=[1-9]|Display [1-9][0-9]*:'; }
until_ok 20 plugged || fail "the overlay display never came"
tap_text "Window menu" || fail "no window menu"
tap_text "Show on monitor" || fail "the menu doesn't offer the monitor"

on_monitor() { [ "$(size)" = "width=1920, height=1080, scale=1.0" ] && [[ $(monitor) =~ ^[0-9]+$ ]]; }
until_ok 20 on_monitor || fail "size: the window isn't the monitor's"
until_ok 20 seen 'xdg_toplevel\] configure.*width: 1920; height: 1080' || fail "size: wev never got it"
pass size

mark
adb shell input swipe $((w / 4)) $((h * 3 / 4)) $((w * 3 / 4)) $((h * 3 / 4)) 300
until_ok 20 seen 'wl_pointer\] motion' || fail "trackpad: a swipe moved nothing"
adb shell input tap $((w / 2)) $((h * 3 / 4))
until_ok 20 seen 'wl_pointer\] button.*\(left\), state: 1' || fail "trackpad: a tap clicked nothing"
! seen 'wl_touch\] down' >/dev/null || fail "trackpad: wev got a touch"
pass trackpad

mark
tap_text Keyboard || fail "keyboard: no button"
keyboard_up() { adb shell dumpsys input_method | grep -q mInputShown=true; }
until_ok 20 keyboard_up || fail "keyboard: it didn't open"
adb shell input text a
until_ok 20 seen "sym: a " || fail "keyboard: wev got no key"
on_monitor || fail "keyboard: it resized the window"
pass keyboard

adb shell input keyevent HOME
unfocused() { [[ $(sent) == *"focused=false"* ]]; }
until_ok 20 unfocused || fail "home: the window still has the focus"
on_monitor || fail "home: the window lost the monitor's size"
[[ $(sent) == *"visible=true"* ]] || fail "home: the window was hidden"
pass home

adb shell am task focus "$task_id" >/dev/null 2>&1
focused() { [[ $(sent) == *"focused=true"* ]]; }
until_ok 20 focused || fail "unplug: the window's task didn't come back"
unplug
on_phone() { [ "$(size)" = "$before" ] && [ "$(monitor)" = - ]; }
until_ok 20 on_phone || fail "unplug: the window isn't the phone's again ($before)"
[ "$(id)" = "$window_id" ] || fail "unplug: another window took its place"
guest "systemctl --user is-active $unit" >/dev/null || fail "unplug: wev ended"
pass unplug
