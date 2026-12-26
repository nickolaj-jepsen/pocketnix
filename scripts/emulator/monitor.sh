#!/usr/bin/env bash
# scripts/emulator/video.sh --no-desktop -- scripts/emulator/monitor.sh
# "Show on monitor" on the video harness's emulator, whose monitor is an overlay display with Android's
# launcher and bars (docs/gui.md, On a monitor): wev's window there, its page as the trackpad and
# keyboard, and the ways there and back. Prints PASS for each step, and exits 1 with what it saw at the
# first that fails. The overlay is drawn over the phone's own screen, and takes no touches there.
# Screenshots, and wev's log, are in the harness's logs.
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd)
: "${POCKETNIX_HARNESS_STATE:?run it through video.sh}"
app=dev.nickolaj.pocketnix.debug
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
  local id
  adb exec-out screencap -p >"$log/monitor-$1.png"
  id=$(overlay_id)
  [ -z "$id" ] || adb exec-out screencap -p -d "$id" >"$log/monitor-$1-overlay.png"
}
fail() {
  echo "FAILED: $*" >&2
  window >&2
  shot failed
  pocketnix control dump >"$log/monitor-dump.txt" 2>&1
  adb shell dumpsys input >"$log/monitor-input.txt" 2>&1
  adb shell dumpsys window >"$log/monitor-window.txt" 2>&1
  [ -z "$unit" ] || guest-journal "$unit" | tee "$log/monitor-wev.log" | tail -20 >&2
  exit 1
}

# Text is matched from a here-string: a grep that stops at its first match, as -q and /dev/null
# make it, kills what still writes to its pipe, and pipefail calls that a failure.

# plug <gravity>: a monitor drawn at that corner of the phone's screen. In quotes, or the phone's shell splits it.
plug() { adb shell "settings put global $overlay '1920x1080/240,$1,should_show_system_decorations,disable_window_interaction'"; }
unplug() { adb shell settings delete global "$overlay" >/dev/null 2>&1; }
trap unplug EXIT
# Its number, another each time it's plugged in.
display=
plugged() {
  display=$(sed -nE 's/^Display id ([0-9]+): .*"Overlay.*/\1/p' <<<"$(adb shell cmd display get-displays)")
  [ -n "$display" ]
}
unplugged() { ! plugged; }

# The dump's line for wev's window, its id, and what the guest was told of it.
window() { grep -E '^gui window [0-9]+ .*wev' <<<"$(pocketnix control dump --lines 1)"; }
id() { window | sed -nE 's/^gui window ([0-9]+) .*/\1/p'; }
sent() { window | sed -nE 's/.* sent=(WindowState\([^)]*\)).*/\1/p'; }
size() { sent | grep -oE 'width=[0-9]+, height=[0-9]+, scale=[0-9.]+'; }
focused() { [[ $(sent) == *"focused=true, visible=true"* ]]; }
unfocused() { [[ $(sent) == *"focused=false, visible=true"* ]]; }

wev_log() { guest-journal "$unit"; }
# seen <regexp>: wev logged it since the last mark.
marked=0
mark() { marked=$(wev_log | wc -l); }
since_mark() { wev_log | tail -n "+$((marked + 1))"; }
seen() { grep -qE "$1" <<<"$(since_mark)"; }

# Android's bars on the monitor: each one's name, its top and bottom edge, and whether it shows.
bars() {
  sed -nE "/^ *Display: mDisplayId=$display /,/^ *Display: mDisplayId=/s/^ *InsetsSource id=.* type=(status|navigation)Bars frame=\[0,([0-9]+)\]\[1920,([0-9]+)\] visible=(true|false) .*/\1 \2 \3 \4/p" \
    <<<"$(adb shell dumpsys window displays)"
}
bars_shown() { [[ $(bars) == *true* && $(bars) != *false* ]]; }
bars_hidden() { [[ $(bars) == *false* && $(bars) != *true* ]]; }
# frame <regexp>: where on the monitor the window of that name is.
frame() { sed -nE "s/^ *[0-9]+: name=($1), .* displayId=$display, .* frame=([^ ]*\]), .*/\2/p" <<<"$(adb shell dumpsys input)"; }
# The app has the whole monitor, and wev's window all that the bars leave of it.
fits() {
  local top=0 bottom=1080 bar from to shows
  while read -r bar from to shows; do
    case $bar:$shows in
      status:true) top=$to ;;
      navigation:true) bottom=$from ;;
    esac
  done <<<"$(bars)"
  [ "$(frame "[0-9a-f]+ $app")" = "[0,0][1920,1080]" ] &&
    [ "$(frame 'gui-surface-[^,]*')" = "[0,$top][1920,$bottom]" ] &&
    [ "$(size)" = "width=1920, height=$((bottom - top)), scale=1.0" ]
}
on_monitor() { [[ $(window) == *" host=MonitorWindow shown=true "*" monitor=$display "* ]] && fits; }
on_phone() { [[ $(window) == *" host=WindowPageView shown=true "*" monitor=- "* ]] && [ "$(size)" = "$before" ]; }

# keys_on <display> [<window>]: Android gives it the hardware keys, and there pocketnix, or that window.
keys_on() {
  grep -qE "FocusedDisplayId: $1 .*FocusedWindows: .*displayId=$1, name='[0-9a-f]+ ${2:-$app}" \
    <<<"$(adb shell dumpsys input | sed -n '/FocusedDisplayId/,/FocusRequests/p' | tr -s '\n ' ' ')"
}
# The launcher takes them as the monitor comes, so a touch on the phone before that is lost on it.
launcher_up() { plugged && keys_on "$display" '[^ ]*Launcher'; }
# A touch on the phone, whose page is there, or a click on the monitor, beside its All Apps.
to_phone() { adb shell input tap $((w / 2)) $((h / 2)) && until_ok 10 keys_on 0; }
to_monitor() { adb shell input mouse -d "$display" tap 200 300 && until_ok 10 keys_on "$display"; }
# uiautomator sees the display that has the keys.
tap_text() { python3 -I -B -c 'import sys; sys.path.insert(0, sys.argv[1]); import ui; ui.tap(sys.argv[2])' "$here" "$1"; }
phone_tap() { to_phone && tap_text "$1"; }
menu() { phone_tap Menu && tap_text "$1"; }

# A USB keyboard, as Android gives its keys to the display with the focus, and the app tells them from `input`'s.
coproc usb { exec adb shell uinput - >"$log/monitor-uinput.log" 2>&1; }
echo '{"id":1,"command":"register","name":"Harness Keyboard","vid":6353,"pid":11330,"bus":"usb","configuration":[{"type":"UI_SET_EVBIT","data":["EV_KEY"]},{"type":"UI_SET_KEYBIT","data":["KEY_LEFTCTRL","KEY_LEFTALT","KEY_A","KEY_B","KEY_C","KEY_M"]}]}' >&"${usb[1]}"
usb_keyboard() { grep -q 'Harness Keyboard' <<<"$(adb shell dumpsys input)"; }
# keys <+KEY or -KEY>…: presses it, or lets it go, each a moment after the last.
keys() {
  local k down
  {
    echo '{"id":1,"command":"updateTimeBase"}'
    for k in "$@"; do
      [[ $k == +* ]] && down=1 || down=0
      printf '{"id":1,"command":"inject","events":["EV_KEY","KEY_%s",%d,"EV_SYN","SYN_REPORT",0]}\n{"id":1,"command":"delay","duration":40}\n' "${k:1}" "$down"
    done
  } >&"${usb[1]}"
}
got_abc() { [ "$(since_mark | grep -A1 'wl_keyboard\] key: .*(pressed)' | sed -nE 's/.*sym: ([^ ]+).*/\1/p' | tr -d '\n')" = abc ]; }
# Three keys, of which wev gets each one once and in order.
types() { mark && keys +A -A +B -B +C -C && until_ok 10 got_abc; }
shortcut() { keys +LEFTCTRL +LEFTALT +M -M -LEFTALT -LEFTCTRL; }

# Android ignores it while the shade is still opening.
close_shade() { adb shell cmd statusbar collapse && ! keys_on "$display" NotificationShade; }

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
# Android opens the keyboard by itself at the first hardware key on the phone.
close_keyboard() { keyboard_down || { menu "Hide keyboard" && until_ok 20 keyboard_down; }; }

# Android 17's image can come up without a navigation bar, and then a tap on the shell's bar is a gesture of the launcher's.
adb shell cmd overlay enable-exclusive --category com.android.internal.systemui.navbar.threebutton || fail "no navigation buttons"
until_ok 20 usb_keyboard || fail "no USB keyboard: $(cat "$log/monitor-uinput.log")"
read -r w h < <(adb shell wm size | sed -n 's/^Physical size: \([0-9]*\)x\([0-9]*\).*/\1 \2/p')
unit=$(guest-client wev wev) || fail "guest-client wev"
# The window's page has the focus. A window that no terminal and no launch opened is the last page before the launcher.
in_front() {
  pocketnix control shell-go launcher && pocketnix control shell-go previous &&
    grep -qE "^shell .* focus=.*/$(id)$" <<<"$(pocketnix control dump --lines 1)"
}
until_ok 60 in_front || fail "wev has no window in the strip"
# The terminal's keyboard may still be closing, which resizes the window in steps.
settled() {
  local was
  keyboard_down && was=$(size) && [ -n "$was" ] && [[ $was != *=0,* ]] && sleep 2 && [ "$(size)" = "$was" ]
}
until_ok 30 settled || fail "the window's size doesn't settle"
before=$(size) window_id=$(id)

mark
plug gravity_top_left || fail "no overlay display"
until_ok 20 launcher_up || fail "the overlay display never came, or has no launcher"
menu "Show on monitor" || fail "the menu doesn't offer the monitor"
until_ok 20 on_monitor || fail "size: the window isn't the monitor's"
until_ok 20 seen 'xdg_toplevel\] configure.*width: 1920; height: 10[0-9][0-9]$' || fail "size: wev never got it"
shot size
pass size

mark
adb shell input swipe $((w / 4)) $((h / 2)) $((w * 3 / 4)) $((h / 2)) 300
# Right of the middle, where the cursor starts.
until_ok 20 seen 'wl_pointer\] motion.* x, y: 1[0-9]{3}\.' || fail "trackpad: a swipe moved nothing"
adb shell input tap $((w / 2)) $((h / 2))
until_ok 20 seen 'wl_pointer\] button.*\(left\), state: 1' || fail "trackpad: a tap clicked nothing"
events=$(since_mark)
grep -qF 'wl_pointer] button' <<<"$events" || fail "trackpad: wev's log is gone"
! grep -qF 'wl_touch] down' <<<"$events" || fail "trackpad: wev got a touch"
shot trackpad
until_ok 10 cursor_drawn || fail "trackpad: no cursor on the monitor where wev has the pointer"
rm "$log/monitor-cursor.raw"
pass trackpad

# Android 16 lets the app hide them only while the monitor has the keys.
[ "$(adb shell getprop ro.build.version.sdk)" -gt 36 ] || to_monitor || fail "bars: a click on the monitor doesn't bring it the keys"
until_ok 20 bars_hidden || fail "bars: they show: $(bars)"
until_ok 20 on_monitor || fail "bars: the window doesn't have their room"
shot bars-hidden
menu "Show Android's bars" || fail "bars: no way to show them"
until_ok 20 bars_shown || fail "bars: they don't show: $(bars)"
until_ok 20 on_monitor || fail "bars: the window overlaps them: $(bars)"
shot bars-shown
pass bars

mark
phone_tap Keyboard || fail "keyboard: no button"
until_ok 20 keyboard_up || fail "keyboard: it didn't open"
adb shell input text a
until_ok 20 seen "sym: a " || fail "keyboard: wev got no key"
tap_text Escape || fail "keyboard: the bar has no keys"
until_ok 20 seen "sym: Escape " || fail "keyboard: wev got no key of the bar's"
on_monitor || fail "keyboard: it resized the window"
shot keyboard
close_keyboard || fail "keyboard: it didn't close"
on_monitor || fail "keyboard: closing it resized the window"
pass keyboard

to_phone || fail "keys: a touch doesn't bring them to the phone"
types || fail "keys: typed on the phone, wev didn't get them all"
to_monitor || fail "keys: a click doesn't bring them to the monitor"
types || fail "keys: typed on the monitor, wev didn't get them all"
pass keys

# All Apps opens over the window and takes the keys. Android 17.0's taskbar is a strip by now, and 16 has none.
if [[ $(bars) == *"navigation 996 "* ]]; then
  adb shell input mouse -d "$display" tap 792 1038
  until_ok 10 keys_on "$display" "Taskbar Overlay" || fail "all-apps: the taskbar doesn't open them"
  until_ok 10 unfocused || fail "all-apps: the window still has the focus"
  shot all-apps
  to_monitor || fail "all-apps: a click doesn't bring the keys back"
  until_ok 10 focused || fail "all-apps: the window hasn't got the focus back"
  types || fail "all-apps: wev didn't get all the keys after them"
  pass all-apps
else
  echo "SKIP all-apps: the monitor has no taskbar that stays"
fi

# So does the notification shade. Android 16 has no status bar there to open it from.
if [[ $(bars) == *status* ]]; then
  adb shell input mouse -d "$display" tap 1830 17
  until_ok 20 keys_on "$display" NotificationShade || fail "shade: the status bar doesn't open it"
  until_ok 10 unfocused || fail "shade: the window still has the focus"
  shot shade
  until_ok 20 close_shade || fail "shade: it doesn't close"
  to_monitor || fail "shade: a click doesn't bring the keys back"
  until_ok 10 focused || fail "shade: the window hasn't got the focus back"
  types || fail "shade: wev didn't get all the keys after it"
  pass shade
else
  echo "SKIP shade: the monitor has no status bar"
fi

close_keyboard || fail "page: the keyboard doesn't close"
to_phone || fail "page: a touch doesn't bring the keys to the phone"
pocketnix control shell-go launcher || fail "page: no other page"
until_ok 20 unfocused || fail "page: the window isn't there, or still has the focus"
on_monitor || fail "page: the window left the monitor"
shot page
pocketnix control shell-go previous || fail "page: no way back"
until_ok 20 focused || fail "page: the window hasn't got the focus back"
pass page

adb shell input keyevent HOME
until_ok 20 unfocused || fail "home: the window isn't there, or still has the focus"
on_monitor || fail "home: the window left the monitor"
shot home
adb shell am start --display 0 -n "$app/dev.nickolaj.pocketnix.MainActivity" >/dev/null 2>&1
until_ok 20 focused || fail "home: the window hasn't got the focus back"
pass home

shortcut
until_ok 20 on_phone || fail "shortcut: Ctrl+Alt+M on the phone doesn't take the window there ($before)"
types || fail "shortcut: wev didn't get all the keys back on the phone"
close_keyboard || fail "shortcut: the keyboard doesn't close"
shortcut
until_ok 20 on_monitor || fail "shortcut: Ctrl+Alt+M doesn't take the window to the monitor"
to_monitor || fail "shortcut: a click doesn't bring the keys to the monitor"
shortcut
until_ok 20 on_phone || fail "shortcut: Ctrl+Alt+M on the monitor doesn't take the window to the phone ($before)"
types || fail "shortcut: wev didn't get all the keys that the monitor had"
pass shortcut

close_keyboard || fail "banner: the keyboard doesn't close"
unplug
until_ok 20 unplugged || fail "banner: the overlay display stays"
plug gravity_bottom_right
until_ok 20 launcher_up || fail "banner: the overlay display never came back, or has no launcher"
to_phone || fail "banner: a touch doesn't bring the keys to the phone"
shot banner
tap_text Show || fail "banner: it isn't there"
until_ok 20 on_monitor || fail "banner: the window isn't on the monitor"
pass banner

unplug
until_ok 20 unplugged || fail "replug: the overlay display stays"
plug gravity_top_left
until_ok 20 plugged || fail "replug: the overlay display never came back"
until_ok 20 on_monitor || fail "replug: the window isn't on the monitor again"
until_ok 10 focused || fail "replug: the window has no focus"
types || fail "replug: wev didn't get all the keys"
shot replug
pass replug

close_keyboard || fail "unplug: the keyboard doesn't close"
unplug
until_ok 20 on_phone || fail "unplug: the window isn't the phone's again ($before)"
[ "$(id)" = "$window_id" ] || fail "unplug: another window took its place"
guest "systemctl --user is-active $unit" >/dev/null || fail "unplug: wev ended"
shot unplug
wev_log >"$log/monitor-wev.log"
pass unplug
