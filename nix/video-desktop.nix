# The desktop a new `video` stream shows by default: sway's config, with a terminal open and a bar
# that a finger can use. The bar's Apps opens a list of the guest's apps (fuzzel), and its Close
# ends the focused window, as a phone has no keyboard shortcut to reach for.
{
  lib,
  writeShellScript,
  writeText,
  writeTextDir,
  coreutils,
  foot,
  fuzzel,
  jq,
  procps,
  sway,
}: let
  # The bridge makes the file once its input devices exist (Desktop::new): a client started before
  # them gets their capability a round trip late.
  afterInput = writeShellScript "pocketnix-desktop-after-input" ''
    ready=$XDG_RUNTIME_DIR/pocketnix-desktop/input-ready
    while [ ! -e "$ready" ]; do
      ${coreutils}/bin/sleep 0.02
    done
    exec "$@"
  '';
  # image-size-ratio: no big icon below the list, as the room is for rows. 1 turns it off; 0 aborts it.
  fuzzelConfig = writeText "pocketnix-desktop-fuzzel.ini" ''
    [main]
    anchor=top
    y-margin=8
    line-height=40
    image-size-ratio=1
    font=sans:size=16
    icon-theme=Adwaita
    terminal=${lib.getExe foot} -e

    [colors]
    background=1e1e2eff
    text=cdd6f4ff
    prompt=cdd6f4ff
    input=cdd6f4ff
    match=89b4faff
    selection=45475aff
    selection-text=cdd6f4ff
    selection-match=89b4faff
    border=89b4faff
  '';
  # A second tap on Apps closes it: it's a window a finger can't otherwise dismiss. Its size is in
  # characters and rows, so it's fitted to the output as it is now, by what this config makes of
  # them: about 16 pixels a character, 54 a row, and 150 for the bar and the prompt. A new user has
  # no ~/.cache, where it keeps what was launched last.
  drawer = writeShellScript "pocketnix-desktop-apps" ''
    ${procps}/bin/pkill -x fuzzel && exit 0
    ${coreutils}/bin/mkdir -p "$HOME/.cache"
    read -r width height < <(${sway}/bin/swaymsg -t get_outputs -r | ${lib.getExe jq} -r '.[0].rect | "\(.width) \(.height)"')
    exec ${lib.getExe fuzzel} --config=${fuzzelConfig} --width=$(((width - 32) / 16)) --lines=$(((height - 150) / 54))
  '';
  # swaybar's status protocol, with click events; a click comes as one JSON object per line.
  bar = writeShellScript "pocketnix-desktop-bar" ''
    printf '{"version":1,"click_events":true}\n[\n'
    printf '[{"name":"apps","full_text":"  Apps  "},{"name":"terminal","full_text":"  Terminal  "},{"name":"close","full_text":"  Close  "}],\n'
    while read -r click; do
      case "$click" in
      *'"apps"'*) ${drawer} & ;;
      *'"terminal"'*) ${lib.getExe foot} & ;;
      *'"close"'*) ${sway}/bin/swaymsg -q kill ;;
      esac
    done
  '';
  # swaybar_command runs one program, with sway's arguments after it.
  swaybar = writeShellScript "pocketnix-desktop-swaybar" ''
    exec ${afterInput} ${sway}/bin/swaybar "$@"
  '';
in
  writeTextDir "etc/sway/config" ''
    default_border none
    default_floating_border normal
    # A tab per window: a phone's width has no room to tile, and a tab is a big target.
    workspace_layout tabbed
    font pango:sans 14
    titlebar_padding 16 12
    # No wallpaper program: windows and the bar cover the output.
    swaybg_command -

    bar {
      position top
      height 56
      font pango:sans 18
      status_padding 12
      status_command ${bar}
      swaybar_command ${swaybar}
      workspace_buttons no
      tray_output none
    }

    bindsym Mod4+Return exec ${lib.getExe foot}
    bindsym Mod4+d exec ${drawer}
    bindsym Mod4+q kill
    floating_modifier Mod4 normal

    exec ${afterInput} ${lib.getExe foot}
  ''
