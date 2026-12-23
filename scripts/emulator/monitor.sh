#!/usr/bin/env bash
# scripts/emulator/video.sh --no-desktop -- scripts/emulator/monitor.sh
# "Show on monitor" on the video harness's emulator, whose monitor is an overlay display: the window
# takes the monitor's size, the phone is its trackpad and keyboard, Home leaves it there, and
# unplugging brings it back. Prints PASS for each step, and exits 1 with what it saw at the first
# that fails. The overlay is drawn over the top of the phone's own screen and takes touches there,
# so every gesture is in the lower half. Screenshots, and wev's log, are in the harness's logs.
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd)
: "${POCKETNIX_HARNESS_STATE:?run it through video.sh}"
overlay=overlay_display_devices
log=$POCKETNIX_HARNESS_STATE/logs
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
# What screencap calls the overlay; nothing without one.
overlay_id() { sed -nE 's/^Display ([0-9]+) .*displayName="Overlay.*/\1/p' <<<"$(adb shell dumpsys SurfaceFlinger --display-id)"; }
# The phone's screen, which the overlay covers a part of, and while there is one the overlay's own.
shot() {
  local display
  adb exec-out screencap -p >"$log/monitor-$1.png"
  display=$(overlay_id)
  [ -z "$display" ] || adb exec-out screencap -p -d "$display" >"$log/monitor-$1-overlay.png"
}
fail() {
  echo "FAILED: $*" >&2
  window >&2
  shot failed
  pocketnix control dump >"$log/monitor-dump.txt" 2>&1
  [ -z "$unit" ] || guest-journal "$unit" | tee "$log/monitor-wev.log" | tail -20 >&2
  exit 1
}
unplug() { adb shell settings delete global "$overlay" >/dev/null 2>&1; }
trap unplug EXIT

# Text is matched from a here-string: a grep that stops at its first match, as -q and /dev/null
# make it, kills what still writes to its pipe, and pipefail calls that a failure.

# The dump's line for wev's window, its id, and one of its fields' values.
window() { grep -E '^gui window [0-9]+ .*wev' <<<"$(pocketnix control dump --lines 1)"; }
id() { window | sed -nE 's/^gui window ([0-9]+) .*/\1/p'; }
sent() { window | sed -nE 's/.* sent=(WindowState\([^)]*\)).*/\1/p'; }
size() { sent | grep -oE 'width=[0-9]+, height=[0-9]+, scale=[0-9.]+'; }
monitor() { window | sed -nE 's/.* monitor=([^ ]+) .*/\1/p'; }
wev_log() { guest-journal "$unit"; }
# seen <regexp>: wev logged it since the last mark.
marked=0
mark() { marked=$(wev_log | wc -l); }
since_mark() { wev_log | tail -n "+$((marked + 1))"; }
seen() { grep -qE "$1" <<<"$(since_mark)"; }
# The window's page has the focus. A window that no terminal and no launch opened is the last page before the launcher.
in_front() {
  pocketnix control shell-go launcher && pocketnix control shell-go previous &&
    grep -qE "^shell .* focus=.*/$(id)$" <<<"$(pocketnix control dump --lines 1)"
}
tap_text() { python3 -I -B -c 'import sys; sys.path.insert(0, sys.argv[1]); import ui; ui.tap(sys.argv[2])' "$here" "$1"; }

# The trackpad's cursor shows on the overlay at wev's last pointer position: white edged with black,
# neither of which wev draws.
cursor_drawn() {
  local at
  at=$(since_mark | sed -nE 's/.*wl_pointer\] motion.* x, y: ([0-9]+)\.[0-9]+, ([0-9]+)\..*/\1 \2/p' | tail -1)
  adb exec-out screencap -d "$(overlay_id)" >"$log/monitor-cursor.raw"
  # shellcheck disable=SC2086 # Two numbers.
  python3 -I -B "$here/cursor_at.py" "$log/monitor-cursor.raw" $at
}

keyboard_up() { grep -q mInputShown=true <<<"$(adb shell dumpsys input_method)"; }
keyboard_down() { grep -q mInputShown=false <<<"$(adb shell dumpsys input_method)"; }

unit=$(guest-client wev wev) || fail "guest-client wev"
shown() { grep -qvE '(width|height)=0,' <<<"$(size)"; }
until_ok 60 in_front || fail "wev has no window in the strip"
until_ok 20 shown || fail "wev's window has no size"
# The terminal's keyboard may still be closing, which resizes the window in steps.
settled() {
  local was
  keyboard_down && was=$(size) && sleep 2 && [ "$(size)" = "$was" ]
}
until_ok 30 settled || fail "the window's size doesn't settle"
window_id=$(id)
task() { sed -nE 's/.*GuiWindowActivity[^ ]* t([0-9]+).*/\1/p' <<<"$(adb shell dumpsys activity activities)" | sort -u; }
# Moved to the monitor from the strip, it would come back from there to a task of its own, with another size.
tap_text "Window menu" || fail "no menu in the shell's bar"
tap_text "Pop out" || fail "the menu doesn't pop the window out"
popped_out() { [[ $(window) == *" host=GuiWindowActivity shown=true "* ]] && shown; }
until_ok 20 popped_out || fail "the window has no task of its own"
until_ok 30 settled || fail "the popped-out window's size doesn't settle"
before=$(size) task_id=$(task)
[[ $task_id =~ ^[0-9]+$ ]] || fail "not one task shows the window: $task_id"
read -r w h < <(adb shell wm size | sed -n 's/^Physical size: \([0-9]*\)x\([0-9]*\).*/\1 \2/p')

# An overlay takes no refresh rate.
mark
adb shell settings put global "$overlay" '1920x1080/320,gravity_top_left' || fail "no overlay display"
plugged() { grep -qE 'mDisplayId=[1-9]|Display [1-9][0-9]*:' <<<"$(adb shell dumpsys display)"; }
until_ok 20 plugged || fail "the overlay display never came"
tap_text "Window menu" || fail "no window menu"
tap_text "Show on monitor" || fail "the menu doesn't offer the monitor"

on_monitor() { [ "$(size)" = "width=1920, height=1080, scale=1.0" ] && [[ $(monitor) =~ ^[0-9]+$ ]]; }
until_ok 20 on_monitor || fail "size: the window isn't the monitor's"
until_ok 20 seen 'xdg_toplevel\] configure.*width: 1920; height: 1080' || fail "size: wev never got it"
shot size
pass size

mark
adb shell input swipe $((w / 4)) $((h * 3 / 4)) $((w * 3 / 4)) $((h * 3 / 4)) 300
# Right of the middle, where the cursor starts.
until_ok 20 seen 'wl_pointer\] motion.* x, y: 1[0-9]{3}\.' || fail "trackpad: a swipe moved nothing"
adb shell input tap $((w / 2)) $((h * 3 / 4))
until_ok 20 seen 'wl_pointer\] button.*\(left\), state: 1' || fail "trackpad: a tap clicked nothing"
events=$(since_mark)
grep -qF 'wl_pointer] button' <<<"$events" || fail "trackpad: wev's log is gone"
! grep -qF 'wl_touch] down' <<<"$events" || fail "trackpad: wev got a touch"
shot trackpad
until_ok 10 cursor_drawn || fail "trackpad: no cursor on the monitor where wev has the pointer"
rm "$log/monitor-cursor.raw"
pass trackpad

mark
tap_text Keyboard || fail "keyboard: no button"
until_ok 20 keyboard_up || fail "keyboard: it didn't open"
adb shell input text a
until_ok 20 seen "sym: a " || fail "keyboard: wev got no key"
on_monitor || fail "keyboard: it resized the window"
shot keyboard
# Closed again, as an open one takes its part of the window the unplugging brings back.
tap_text Keyboard || fail "keyboard: no button to close it"
until_ok 20 keyboard_down || fail "keyboard: it didn't close"
on_monitor || fail "keyboard: closing it resized the window"
pass keyboard

adb shell input keyevent HOME
unfocused() { [[ $(sent) == *"focused=false"* ]]; }
until_ok 20 unfocused || fail "home: the window still has the focus"
on_monitor || fail "home: the window lost the monitor's size"
[[ $(sent) == *"visible=true"* ]] || fail "home: the window was hidden"
shot home
pass home

adb shell am task focus "$task_id" >/dev/null 2>&1
focused() { [[ $(sent) == *"focused=true"* ]]; }
until_ok 20 focused || fail "unplug: the window's task didn't come back"
unplug
on_phone() { [ "$(size)" = "$before" ] && [ "$(monitor)" = - ]; }
until_ok 20 on_phone || fail "unplug: the window isn't the phone's again ($before)"
[ "$(id)" = "$window_id" ] || fail "unplug: another window took its place"
guest "systemctl --user is-active $unit" >/dev/null || fail "unplug: wev ended"
shot unplug
wev_log >"$log/monitor-wev.log"
pass unplug
