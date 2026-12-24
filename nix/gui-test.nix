# A guest with gui.enable: the compositor, the agent's gui and audio streams,
# the app list, the clipboard bridge and frames read from guest RAM on the
# host, driven the way the app drives them.
{
  pkgs,
  self,
}: let
  inherit (pkgs) lib;
  cli = self.packages.${pkgs.stdenv.hostPlatform.system}.pocketnix-cli;
  wire = import ./wire.nix;
  sockets = wire.values wire.paths.sockets;
  # nix/wire.nix's GUI constants, by their names, as Python.
  guiConstants = lib.concatMapStrings (e: "${e.name} = ${
    if e ? bit
    then "1 << ${toString e.bit}"
    else builtins.toJSON e.value
  }\n") (lib.concatMap (g: g.entries) (lib.attrValues wire.gui));
  silence = pkgs.runCommand "silence.wav" {} "${pkgs.sox}/bin/sox -n -r 48000 -c 2 -t wav $out trim 0 30";
  # Speaks the app's side offering video through the command it's given, shows every
  # window, and returns once a surface's commit is a keyframe.
  videoProbe = pkgs.writers.writePython3Bin "gui-video-probe" {flakeIgnore = ["E501"];} ''
    import json
    import struct
    import subprocess
    import sys

    ${guiConstants}
    HEADER = ">HHIIIHBBBBHiiIIIIIIIIiIIIQ"


    def read_exact(f, n):
        b = f.read(n)
        if len(b) != n:
            sys.exit(f"stream ended after {len(b)} of {n} bytes")
        return b


    def send_json(f, msg):
        b = json.dumps(msg).encode()
        f.write(struct.pack(">BI", JSON, len(b)) + b)
        f.flush()


    p = subprocess.Popen(sys.argv[1:], stdin=subprocess.PIPE, stdout=subprocess.PIPE)
    send_json(p.stdin, {"type": "hello", "version": VERSION, "minVersion": MIN_VERSION, "app": "gui-video-probe",
                        HELLO_VIDEO_CODECS: [CODEC_H264], HELLO_VIDEO_SURFACES: 1})
    while True:
        typ, length = struct.unpack(">BI", read_exact(p.stdout, 5))
        payload = read_exact(p.stdout, length)
        if typ == JSON:
            msg = json.loads(payload)
            if msg.get("type") == "error":
                sys.exit("compositor error: " + msg.get("message", ""))
            if msg.get("type") == "toplevel":
                send_json(p.stdin, {"type": "window", "id": msg["id"], "width": 0, "height": 0, "scale": 1.0,
                                    "focused": True, "visible": True, "maximized": False, "fullscreen": False})
        elif typ == COMMIT:
            fields = struct.unpack(HEADER, payload[:struct.calcsize(HEADER)])
            flags, seq, encoding = fields[1], fields[4], fields[7]
            # Keeps the client's frame callbacks coming.
            p.stdin.write(struct.pack(">BIII", PRESENTED, 8, fields[3], seq))
            p.stdin.flush()
            if encoding == ENCODING_VIDEO and flags & FLAG_FULL:
                print("keyframe")
                sys.exit(0)
  '';
  # Speaks the app's side of docs/gui-protocol.md through the command it's
  # given (`pocketnix agent … gui`) up to `ready`, and prints what the replay
  # held as JSON. Fails without a toplevel of --want-app. With --launch, it
  # then launches that entry and waits for its window and its icon. With
  # --wait-app, it says "ready" on stderr and waits for an app list pushed
  # after the replay that has that entry. With --type, it focuses that app's
  # window, presents its commits, commits "héllo " through its text input
  # and then types "wörld\n", waiting each time for the client to move its
  # cursor. With --guest-ram, it says it maps guest RAM and asks for hashes,
  # lists each PAGES commit's page addresses, and never releases them: after
  # printing, it holds the connection, so the pages stay pinned, until killed.
  probe = pkgs.writers.writePython3Bin "gui-probe" {flakeIgnore = ["E501"];} ''
    import json
    import struct
    import subprocess
    import sys
    import time

    ${guiConstants}
    HEADER = ">HHIIIHBBBBHiiIIIIIIIIiIIIQ"


    def read_exact(f, n):
        b = f.read(n)
        if len(b) != n:
            sys.exit(f"stream ended after {len(b)} of {n} bytes")
        return b


    def read_frame(f):
        typ, length = struct.unpack(">BI", read_exact(f, 5))
        if length > MAX_FRAME_PAYLOAD:
            sys.exit(f"frame of {length} bytes")
        return typ, read_exact(f, length)


    def send_json(f, msg):
        b = json.dumps(msg).encode()
        f.write(struct.pack(">BI", JSON, len(b)) + b)
        f.flush()


    args = sys.argv[1:]
    want = launch = wait_app = type_app = None
    guest_ram = args[:1] == ["--guest-ram"]
    if guest_ram:
        args = args[1:]
    while args[:1] in (["--want-app"], ["--launch"], ["--wait-app"], ["--type"]):
        if args[0] == "--want-app":
            want = args[1]
        elif args[0] == "--wait-app":
            wait_app = args[1]
        elif args[0] == "--type":
            type_app = args[1]
        else:
            launch = args[1]
        args = args[2:]
    p = subprocess.Popen(args, stdin=subprocess.PIPE, stdout=subprocess.PIPE)
    send_json(p.stdin, {"type": "hello", "version": VERSION, "minVersion": MIN_VERSION, "app": "gui-probe", "hashes": guest_ram, "guestRam": guest_ram})
    out = {"toplevels": [], "surfaces": [], "commits": []}
    pending = None
    ready = False
    typing = {"window": 0, "stage": 0, "rect": None}


    def focus(window):
        typing["window"] = window
        send_json(p.stdin, {"type": "window", "id": window, "width": 0, "height": 0, "scale": 1.0,
                            "focused": True, "visible": True, "maximized": False, "fullscreen": False})


    def text_input(msg):
        if not typing["window"] or msg["window"] != typing["window"] or msg["session"] == 0:
            return
        if typing["stage"] == 0:
            out["textInput"] = msg
            send_json(p.stdin, {"type": "ime", "session": msg["session"], "serial": 1, "commit": "héllo "})
            typing["stage"] = 1
        elif typing["stage"] == 1 and msg["applied"] >= 1:
            typing["rect"] = msg["cursorRect"]
            send_json(p.stdin, {"type": "text", "window": typing["window"], "text": "wörld\n"})
            typing["stage"] = 2
        elif typing["stage"] == 2 and msg["cursorRect"] != typing["rect"]:
            out["typed"] = True


    def done():
        if not ready:
            return False
        if type_app:
            return "typed" in out
        if wait_app:
            return "pushed" in out
        if not launch:
            return True
        return "launched" in out and "icon" in out


    while not done():
        typ, payload = read_frame(p.stdout)
        if pending is not None and typ != COMMIT_DATA:
            sys.exit(f"frame {typ} inside commit {pending['seq']}")
        if typ == JSON:
            msg = json.loads(payload)
            t = msg.get("type")
            if t == "error":
                sys.exit("compositor error: " + msg.get("message", ""))
            if t == "hello":
                out["hello"] = msg
            elif t == "toplevel":
                out["toplevels"].append(msg)
                if launch and ready and msg.get("launch") == "vm-test":
                    out["launched"] = msg
                if type_app and ready and not typing["window"] and msg.get("appId") == type_app:
                    focus(msg["id"])
            elif t == "text-input":
                text_input(msg)
            elif t == "surface":
                out["surfaces"].append(msg)
            elif t == "apps":
                out["apps"] = msg["apps"]
                if ready and any(a["id"] == wait_app for a in msg["apps"]):
                    out["pushed"] = True
            elif t == "launch-failed":
                sys.exit(f"launch failed: {msg}")
            elif t == "ready":
                ready = True
                if type_app:
                    top = next((x for x in out["toplevels"] if x["appId"] == type_app), None)
                    if top:
                        focus(top["id"])
                if wait_app:
                    print("ready", file=sys.stderr, flush=True)
                if launch:
                    entry = next((a for a in out.get("apps", []) if a["id"] == launch), None)
                    if entry is None:
                        sys.exit(f"no {launch} in the app list: {out.get('apps')}")
                    send_json(p.stdin, {"type": "launch", "id": "vm-test", "app": launch, "action": "", "tab": ""})
                    send_json(p.stdin, {"type": "icon", "icon": entry["icon"], "size": 64})
        elif typ == ICON:
            size, key_len = struct.unpack(">HB", payload[:3])
            out["icon"] = {"size": size, "key": payload[3:3 + key_len].decode(), "png": payload[3 + key_len:3 + key_len + 24].hex()}
        elif typ == COMMIT:
            f = struct.unpack(HEADER, payload[:COMMIT_HEADER_SIZE])
            header_size, flags, surface, window, seq = f[:5]
            rects, length = f[22], f[23]
            c = {"surface": surface, "window": window, "seq": seq, "flags": flags, "dataLength": length}
            data = payload[header_size + 16 * rects:]
            c["received"] = len(data)
            if f[7] == ENCODING_PAGES:
                c["data"] = bytearray(data)
                c["hash"] = f[25]
                c["pixelBytes"] = sum(w * h * 4 for _, _, w, h in struct.iter_unpack(">IIII", payload[header_size:header_size + 16 * rects]))
            out["commits"].append(c)
            # Typing needs the client to redraw, which waits for its frame callbacks.
            if type_app and not flags & FLAG_GROUPED:
                p.stdin.write(struct.pack(">BIII", PRESENTED, 8, window, seq))
                p.stdin.flush()
            if c["received"] < length:
                pending = c
        elif typ == COMMIT_DATA:
            (seq,) = struct.unpack(">I", payload[:4])
            if pending is None or pending["seq"] != seq:
                sys.exit(f"COMMIT_DATA for {seq} outside its commit")
            pending["received"] += len(payload) - 4
            if "data" in pending:
                pending["data"] += payload[4:]
            if pending["received"] >= pending["dataLength"]:
                pending = None
    for c in out["commits"]:
        if c["received"] != c["dataLength"]:
            sys.exit(f"commit {c['seq']}: {c['received']} bytes, dataLength {c['dataLength']}")
        if "data" in c:
            c["pages"] = [a for (a,) in struct.iter_unpack(">Q", c.pop("data")[4:])]
    if want and not any(t.get("appId") == want for t in out["toplevels"]):
        sys.exit(f"no {want} toplevel in {out['toplevels']}")
    print(json.dumps(out), flush=True)
    while guest_ram:
        time.sleep(60)
    p.stdin.close()
    p.terminate()
  '';
  # Connects straight to the GUI socket at its argument and says the app's
  # hello: prints "hello" if the compositor answers, "refused" if it closes.
  peer = pkgs.writers.writePython3Bin "gui-peer" {flakeIgnore = ["E501"];} ''
    import json
    import socket
    import struct
    import sys

    ${guiConstants}
    s = socket.socket(socket.AF_UNIX)
    s.settimeout(30)
    s.connect(sys.argv[1])
    hello = json.dumps({"type": "hello", "version": VERSION, "minVersion": MIN_VERSION, "app": "gui-peer"}).encode()
    try:
        s.sendall(struct.pack(">BI", JSON, len(hello)) + hello)
        got = s.recv(1)
    except (BrokenPipeError, ConnectionResetError):
        got = b""
    print("hello" if got else "refused")
  '';
in
  pkgs.testers.runNixOSTest {
    name = "pocketnix-gui";
    # gui.enable sets an overlay.
    node.pkgsReadOnly = false;

    nodes.phone = {config, ...}: {
      imports = [self.nixosModules.default ../example/configuration.nix];
      # Its options manual would rebuild the node for every option's text; the options-doc check renders them.
      documentation.nixos.enable = false;
      pocketnix.guest = {
        avf.enable = false;
        agent.listen = ["tcp:127.0.0.1:9100"];
        gui = {
          enable = true;
          perWindowVideo = true;
          appDefaults.foot.size = "compact";
        };
        terminal.profiles.env.command = ''printf 'wayland:%s ozone:%s tab:%s\n' "$WAYLAND_DISPLAY" "$NIXOS_OZONE_WL" "$POCKETNIX_TAB"'';
      };
      environment.systemPackages = [pkgs.foot];
      # For the user's own theme, whose changes need its service.
      programs.dconf.enable = true;
      # Neither root nor the session user: the compositor must refuse it.
      users.users.third.isNormalUser = true;
      virtualisation.memorySize = 2048;
      virtualisation.qemu.options = [
        # The phone's sound card, played nowhere.
        "-audiodev none,id=snd0"
        "-device virtio-sound-pci,audiodev=snd0"
        # RAM the host reads, as the app maps a phone guest's: the file guest-ram in the
        # machine's state directory, QEMU's working directory.
        "-object memory-backend-file,id=guest-ram,size=${toString config.virtualisation.memorySize}M,mem-path=guest-ram,share=on"
        "-machine memory-backend=guest-ram"
      ];
      # Its memfd would take over guest RAM; the file above is shared memory too.
      virtualisation.qemu.enableSharedMemory = false;
      # Test VMs leave it out unless asked; the switch subtest needs it.
      system.switch.enable = true;
      # The store is the host's, seen through an overlay, and the guest's Nix database
      # registers only the system's closure: the collection in the agent's prune after
      # boot deletes the probes and the CLI under the test script. Null skips it.
      pocketnix.guest.updates.keepGenerations = null;
    };

    testScript = {nodes, ...}: ''
      import json
      import os
      import time

      A = "${cli}/bin/pocketnix agent --connect tcp:127.0.0.1:9100"


      def content_hash(b):
          """docs/gui-protocol.md's Content hash."""
          m = (1 << 64) - 1
          h = 0xcbf29ce484222325
          whole = len(b) // 8 * 8
          for i in range(0, whole, 8):
              h = (h ^ int.from_bytes(b[i:i + 8], "little")) * 0x100000001b3 & m
              h = (h << 29 | h >> 35) & m
          for x in b[whole:]:
              h = (h ^ x) * 0x100000001b3 & m
          return h


      def user(cmd):
          return f"runuser -u nixos -- env XDG_RUNTIME_DIR=/run/user/1000 {cmd}"


      def replay(*flags):
          out = phone.wait_until_succeeds(f"timeout 60 ${probe}/bin/gui-probe {' '.join(flags)} {A} gui", timeout=180)
          return json.loads(out)


      start_all()
      phone.wait_for_unit("pocketnix-agent.service")
      phone.wait_for_open_port(9100)
      # Lingering starts it, and with it the sockets.
      phone.wait_for_unit("user@1000.service")
      phone.wait_for_unit("pocketnix-gui.socket", "nixos")
      phone.wait_for_unit("pocketnix-wayland.socket", "nixos")

      with subtest("the config push turns GUI on, with the module's app settings"):
          cfg = json.loads(phone.succeed(f"{A} config"))
          gui = cfg["gui"]
          assert gui["enable"] is True and gui["appDefaults"] == {"foot": {"size": "compact"}}, gui
          assert gui["defaults"] == json.loads('${builtins.toJSON nodes.phone.pocketnix.guest.gui.defaults}'), gui

      with subtest("tabs and user services get the Wayland display"):
          out = phone.succeed(f"{A} exec --profile env")
          assert "wayland:${sockets.WAYLAND_DISPLAY} ozone:1 tab:" in out, out
          assert "tab: " not in out, out
          env = phone.succeed(user("systemctl --user show-environment"))
          assert "WAYLAND_DISPLAY=${sockets.WAYLAND_DISPLAY}" in env, env
          assert "NIXOS_OZONE_WL=1" in env, env

      with subtest("a switch brings GUI up in a user manager that's already running"):
          # As before a switch that turns GUI on, from a generation with the GPU on:
          # no sockets, no Wayland display, and the GPU's variable.
          phone.succeed(user("systemctl --user stop pocketnix-gui.socket pocketnix-wayland.socket"))
          phone.succeed(user("systemctl --user unset-environment WAYLAND_DISPLAY NIXOS_OZONE_WL"))
          phone.succeed(user("systemctl --user set-environment MESA_VK_WSI_DEBUG=sw POCKETNIX_SESSION_ENV=MESA_VK_WSI_DEBUG"))
          phone.succeed("/run/current-system/bin/switch-to-configuration test")
          phone.wait_for_unit("pocketnix-gui.socket", "nixos")
          phone.wait_for_unit("pocketnix-wayland.socket", "nixos")
          env = phone.succeed(user("systemctl --user show-environment"))
          assert "WAYLAND_DISPLAY=${sockets.WAYLAND_DISPLAY}" in env, env
          assert "NIXOS_OZONE_WL=1" in env, env
          # Unset when this generation has the GPU off.
          assert ("MESA_VK_WSI_DEBUG=sw" in env) == ${
        if nodes.phone.pocketnix.guest.gpu.enable
        then "True"
        else "False"
      }, env

      with subtest("a Wayland client starts the compositor"):
          phone.fail(user("systemctl --user is-active pocketnix-compositor.service"))
          # Gets WAYLAND_DISPLAY from the user manager, like any user service.
          phone.succeed(user("systemd-run --user --unit=foot foot"))
          # Not wait_for_unit: until foot connects, the unit is inactive with no job, which it fails on.
          phone.wait_until_succeeds(user("systemctl --user is-active pocketnix-compositor.service"))

      with subtest("Wayland apps share the clipboard with Android"):
          def wl(cmd):
              return user(f"env WAYLAND_DISPLAY=${sockets.WAYLAND_DISPLAY} {cmd}")

          def events(kind):
              return [e for e in map(json.loads, phone.succeed("cat /tmp/events").splitlines()) if e["type"] == kind]

          def clips_are(*texts):
              retry(lambda _: [e["text"] for e in events("guest-clipboard")] == list(texts), timeout_seconds=60)

          # The compositor brings the bridge up with it.
          phone.wait_for_unit("pocketnix-clipboard.service", "nixos")
          phone.succeed(f"systemd-run --unit=events sh -c '{A} events > /tmp/events'")
          # Refused until the events stream is connected.
          phone.wait_until_succeeds(user("pocketnix-guest notify clipboard"), timeout=30)
          phone.succeed(wl("wl-copy from-wayland"))
          clips_are("from-wayland")
          phone.succeed(f"{A} set-clipboard from-android")
          phone.wait_until_succeeds(wl("wl-paste -n") + " | grep -qx from-android", timeout=30)
          # from-android coming back would show before third.
          phone.succeed(wl("wl-copy third"))
          clips_are("from-wayland", "third")
          phone.succeed(wl("wl-copy --sensitive secret"))
          clips_are("from-wayland", "third", "secret")
          assert events("guest-clipboard")[-1].get("sensitive") is True, events("guest-clipboard")
          # A password manager's copy on Android reaches Wayland marked as wl-copy --sensitive marks it.
          phone.succeed(f"{A} set-clipboard --sensitive android-secret")
          phone.wait_until_succeeds(wl("wl-paste -n") + " | grep -qx android-secret", timeout=30)
          phone.succeed(wl("wl-paste -n --type x-kde-passwordManagerHint") + " | grep -qx secret")
          # android-secret coming back would show before fourth.
          phone.succeed(wl("wl-copy fourth"))
          clips_are("from-wayland", "third", "secret", "fourth")

          phone.succeed("head -c 100000 /dev/urandom >/tmp/wayland.png")
          phone.succeed(wl("wl-copy --type image/png </tmp/wayland.png"))
          retry(lambda _: bool(events("guest-clipboard-data")), timeout_seconds=60)
          e = events("guest-clipboard-data")[-1]
          assert e["mime"] == "image/png", e
          phone.succeed(f"{A} save-answer {e['ref']} /tmp/from-wayland.png")
          phone.succeed("cmp /tmp/wayland.png /tmp/from-wayland.png")

          phone.succeed("head -c 100000 /dev/urandom >/tmp/android.png")
          phone.succeed(f"{A} set-clipboard --type image/png \"\"")
          retry(lambda _: bool(events("clipboard-request")), timeout_seconds=60)
          e = events("clipboard-request")[-1]
          assert e["mime"] == "image/png", e
          phone.succeed(f"{A} paste-answer {e['ref']} /tmp/android.png")
          phone.wait_until_succeeds(wl("wl-paste --type image/png") + " | cmp - /tmp/android.png", timeout=30)

      with subtest("apps are told of the phone's light or dark theme, and of its changes"):
          def setting(namespace, key):
              out = phone.succeed(user(
                  "busctl --user --json=short call org.freedesktop.portal.Desktop /org/freedesktop/portal/desktop"
                  f" org.freedesktop.portal.Settings ReadOne ss {namespace} {key}"
              ))
              return json.loads(out)["data"][0]["data"]

          # The user's own setting, which the GTK backend reads, counts until the phone has said.
          def own_scheme(value):
              phone.succeed(user(f"dconf write /org/gnome/desktop/interface/color-scheme \"'{value}'\""))

          own_scheme("prefer-light")
          phone.wait_until_succeeds(user(
              "busctl --user get-property org.freedesktop.portal.Desktop /org/freedesktop/portal/desktop org.freedesktop.portal.Settings version"
          ), timeout=60)
          assert setting("org.freedesktop.appearance", "color-scheme") == 2
          phone.succeed(user(
              "systemd-run --user --unit=theme-signals busctl --user --json=short monitor"
              " --match=\"type='signal',interface='org.freedesktop.portal.Settings',member='SettingChanged'\""
          ))
          def signalled():
              out = phone.succeed("journalctl -b -o cat _SYSTEMD_USER_UNIT=theme-signals.service")
              sent = [json.loads(line)["payload"]["data"] for line in out.splitlines() if line.startswith("{")]
              return [value["data"] for namespace, key, value in sent if (namespace, key) == ("org.freedesktop.appearance", "color-scheme")]

          def monitoring(_):
              phone.succeed(user("busctl --user emit /probe org.freedesktop.portal.Settings SettingChanged ssv probe probe u 0"))
              return "probe" in phone.succeed("journalctl -b -o cat _SYSTEMD_USER_UNIT=theme-signals.service")

          retry(monitoring, timeout_seconds=30)
          phone.succeed(f"""systemd-run --unit=theme-dark {A} host-state '{{"online":true,"dark":true}}'""")
          retry(lambda _: signalled() == [1], timeout_seconds=30)
          assert setting("org.freedesktop.appearance", "color-scheme") == 1
          # A later change of the user's own, which the portal passes on to running apps, doesn't stand.
          own_scheme("default")
          retry(lambda _: signalled() == [1, 0, 1], timeout_seconds=30)
          # Every other key is still the GTK backend's.
          assert setting("org.gnome.desktop.interface", "color-scheme") == "default"
          phone.succeed("systemctl stop theme-dark")
          assert setting("org.freedesktop.appearance", "color-scheme") == 1, "it stays without the app"
          phone.succeed(f"""systemd-run --unit=theme-light {A} host-state '{{"online":true,"dark":false}}'""")
          retry(lambda _: setting("org.freedesktop.appearance", "color-scheme") == 2, timeout_seconds=30)
          phone.succeed("systemctl stop theme-light")
          phone.succeed(user("systemctl --user stop theme-signals"))

      with subtest("the user's apps get sound, SVG images and the FileChooser portal"):
          # The user has no seat session: PipeWire finds the card only through the audio group.
          phone.wait_until_succeeds(user("wpctl inspect @DEFAULT_AUDIO_SINK@"), timeout=60)
          phone.succeed(user("systemd-run --user --unit=silence ${pkgs.pipewire}/bin/pw-play ${silence}"))
          phone.wait_until_succeeds("grep -x 'format: S16_LE' /proc/asound/card0/pcm0p/sub0/hw_params", timeout=30)
          phone.succeed("printf '<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"8\" height=\"8\"/>' >/tmp/dot.svg")
          phone.succeed(user("bash -lc '${pkgs.gdk-pixbuf}/bin/gdk-pixbuf-thumbnailer -s 8 /tmp/dot.svg /tmp/dot.png'"))
          phone.succeed("test -s /tmp/dot.png")
          # Activates xdg-desktop-portal, which exports FileChooser only if the GTK portal implements it.
          phone.wait_until_succeeds(user(
              "busctl --user get-property org.freedesktop.portal.Desktop /org/freedesktop/portal/desktop org.freedesktop.portal.FileChooser version"
          ), timeout=60)

      with subtest("sound played to the Android output reaches the agent's audio stream"):
          phone.succeed("test -p /run/pocketnix-audio")
          phone.succeed(f"{A} audio >/tmp/sound.raw 2>/tmp/sound.err &")
          phone.succeed(user("systemd-run --user --unit=android-sound ${pkgs.pipewire}/bin/pw-play --target pocketnix-android ${silence}"))
          phone.wait_until_succeeds("test $(stat -c %s /tmp/sound.raw) -ge 19200", timeout=30)

      with subtest("the gui stream reaches the compositor and gets the replay"):
          first = replay("--want-app", "foot")
          assert first["hello"]["version"] == 2, first["hello"]
          assert first["hello"]["instance"], first["hello"]
          foot = next(t for t in first["toplevels"] if t["appId"] == "foot")
          full = [c for c in first["commits"] if c["window"] == foot["id"] and c["flags"] & 0b11 == 0b11]
          assert full and all(c["dataLength"] > 0 for c in full), first["commits"]

      with subtest("the GUI socket admits root and its own uid, and refuses a third uid by its credentials"):
          sock = "/run/user/1000/${sockets.GUISocket}"
          peer = "${peer}/bin/gui-peer " + sock
          # Past the file modes that normally stop it first, so what's tested is the peer check.
          phone.succeed(f"chmod 711 /run/user/1000 && chmod 666 {sock}")
          assert phone.succeed(f"runuser -u third -- {peer}").strip() == "refused"
          assert phone.succeed(peer).strip() == "hello"
          assert phone.succeed(user(peer)).strip() == "hello"
          phone.succeed(f"chmod 700 /run/user/1000 && chmod 600 {sock}")

      with subtest("big frames cross as pages the agent pins, where the host reads them"):
          phone.succeed(f"${probe}/bin/gui-probe --guest-ram --want-app foot {A} gui >/tmp/pages.json 2>/tmp/pages.err &")
          # Done once it prints, or once it dies, when its stderr says why.
          phone.wait_until_succeeds("test -s /tmp/pages.json || ! pgrep -f '[g]ui-probe --guest-ram'", timeout=60)
          phone.succeed("test -s /tmp/pages.json || { cat /tmp/pages.err >&2; false; }")
          paged = json.loads(phone.succeed("cat /tmp/pages.json"))["commits"]
          full = [c for c in paged if "pages" in c and c["flags"] & 0b11 == 0b11]
          assert full, paged
          # On x86's pc machine, guest RAM below 4 GiB is the file at its guest-physical address.
          with open(phone.state_dir / "guest-ram", "rb") as ram:
              for c in full:
                  data = b"".join(os.pread(ram.fileno(), 4096, a) for a in c["pages"])[:c["pixelBytes"]]
                  assert content_hash(data) == c["hash"], c["seq"]
          phone.succeed("pkill -f 'gui-probe --guest-ram'")

      with subtest("a busy window goes as video, through the module's encoder"):
          bench = "${self.packages.${pkgs.stdenv.hostPlatform.system}.pocketnix-compositor}/bin/pocketnix-gui-bench"
          phone.succeed(user(f"systemd-run --user --unit=video-noise --setenv=WAYLAND_DISPLAY=wayland-0 {bench} client --mode noise --duration 120"))
          assert "keyframe" in phone.succeed(f"timeout 90 ${videoProbe}/bin/gui-video-probe {A} gui")
          phone.succeed(user("systemctl --user stop video-noise"))

      with subtest("windows outlive the agent"):
          phone.succeed("systemctl restart pocketnix-agent.service")
          phone.wait_for_open_port(9100)
          again = replay("--want-app", "foot")
          assert again["hello"]["instance"] == first["hello"]["instance"], again["hello"]
          assert any(t["id"] == foot["id"] and t["appId"] == "foot" for t in again["toplevels"]), again["toplevels"]
          phone.succeed(user("systemctl --user is-active foot.service"))

      with subtest("the app list has the system profile's apps, and a launch from it opens one"):
          launched = replay("--want-app", "foot", "--launch", "foot")
          apps = {a["id"]: a for a in launched["apps"]}
          assert apps.get("foot", {}).get("icon"), sorted(apps)
          # The window started by hand is named after its entry too.
          assert next(t for t in launched["toplevels"] if t["id"] == foot["id"])["app"] == "foot", launched["toplevels"]
          win = launched["launched"]
          assert (win["app"], win["appId"], win["tab"], win["window"]) == ("foot", "foot", "", win["id"]), win
          assert win["id"] != foot["id"], win
          icon = launched["icon"]
          assert (icon["key"], icon["size"]) == (apps["foot"]["icon"], 64), icon
          png = bytes.fromhex(icon["png"])
          assert png[:8] == b"\x89PNG\r\n\x1a\n" and png[16:24] == (64).to_bytes(4, "big") * 2, icon
          scopes = phone.succeed(user("systemctl --user list-units --plain --no-legend --state=running 'app-pocketnix-foot-*.scope'"))
          assert scopes.startswith("app-pocketnix-foot-"), scopes
          slice = phone.succeed(user(f"systemctl --user show -P Slice {scopes.split()[0]}")).strip()
          assert slice == "app.slice", slice

      with subtest("a reload rescans the app list and keeps the windows"):
          apps = "/home/nixos/.local/share/applications"
          phone.succeed(user(f"mkdir -p {apps}"))
          # Lets the rescan the mkdir scheduled run first: each waits out the compositor's RESCAN_DEBOUNCE.
          time.sleep(3)
          # Every replay rescans, so the probe stays connected through the mount and the reload.
          phone.succeed(f"${probe}/bin/gui-probe --wait-app pocketnix-mounted {A} gui >/tmp/pushed.json 2>/tmp/probe.err &")
          phone.wait_until_succeeds("grep -q ready /tmp/probe.err")
          # A mount makes no inotify event: only a rescan finds what it brings.
          phone.succeed("mkdir /tmp/apps")
          phone.succeed("printf '[Desktop Entry]\\nType=Application\\nName=Mounted\\nExec=foot\\n' >/tmp/apps/pocketnix-mounted.desktop")
          phone.succeed(f"chmod -R a+rX /tmp/apps && mount --bind /tmp/apps {apps}")
          time.sleep(3)
          phone.fail("test -s /tmp/pushed.json")
          pid = phone.succeed(user("systemctl --user show -P MainPID pocketnix-compositor.service")).strip()
          phone.succeed(user("systemctl --user reload pocketnix-compositor.service"))
          phone.wait_until_succeeds("test -s /tmp/pushed.json", timeout=30)
          after = phone.succeed(user("systemctl --user show -P MainPID pocketnix-compositor.service")).strip()
          assert after == pid, (pid, after)
          assert any(t["id"] == foot["id"] for t in replay()["toplevels"])
          phone.succeed(f"umount {apps}")

      with subtest("foot takes text from the IME and as typed keys"):
          phone.succeed(user("systemd-run --user --unit=typed foot --app-id=typed sh -c 'cat >/home/nixos/typed'"))
          typed = replay("--want-app", "typed", "--type", "typed")
          ti = typed["textInput"]
          assert ti["purpose"] == "terminal" and ti["session"] >= 1, ti
          phone.wait_until_succeeds("grep -q wörld /home/nixos/typed", timeout=30)
          content = phone.succeed("cat /home/nixos/typed")
          assert content == "héllo wörld\n", repr(content)
    '';
  }
