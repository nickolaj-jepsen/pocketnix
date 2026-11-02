# A remote machine, reached from a client node as the app reaches it: every
# agent stream an ssh streamlocal channel to the agent's unix socket. Covers
# nixosModules.remote, then the same through `nix run .#remote-agent`'s program.
{
  pkgs,
  self,
}: let
  inherit (pkgs) lib;
  inherit (import (pkgs.path + "/nixos/tests/ssh-keys.nix") pkgs) snakeOilPrivateKey snakeOilPublicKey;
  system = pkgs.stdenv.hostPlatform.system;
  cli = self.packages.${system}.pocketnix-cli;
  foreground = self.apps.${system}.remote-agent.program;
  inherit (import ./gui-units.nix {inherit lib pkgs;}) remote;
  wire = import ./wire.nix;
  # Named nix/wire.nix's constants of one section, as Python.
  constants = section:
    lib.concatMapStrings (e: "${e.name} = ${
      if e ? bit
      then "1 << ${toString e.bit}"
      else builtins.toJSON e.value
    }\n") (lib.concatMap (g: g.entries) (lib.filter (g: g ? entries) (lib.attrValues section)));
  agentNames = lib.listToAttrs (map (e: lib.nameValuePair e.name e.value) (lib.filter (e: e ? value) (lib.concatMap (g: g.entries) (lib.filter (g: g ? entries) (lib.attrValues wire.agent)))));
  # As the app's key would be authorized: `permitopen` can't name a socket, and
  # any `permitopen` refuses every streamlocal channel.
  authorized = ["restrict,port-forwarding ${snakeOilPublicKey}"];
  users = {
    # nixosModules.remote's.
    alice = 1000;
    # Has a manager of its own, but must get no agent, and reach none.
    bob = 1001;
    # Runs the foreground agent.
    carol = 1002;
  };
  rt = name: "/run/user/${toString users.${name}}";

  # Speaks the app's control stream to the socket in its first argument, sends
  # each request in the JSON list in its second, and prints the Hello, each
  # request's answer by type, and the snapshots before them.
  controlProbe = pkgs.writers.writePython3Bin "control-probe" {flakeIgnore = ["E501"];} ''
    import json
    import socket
    import sys

    ${constants wire.agent}
    s = socket.socket(socket.AF_UNIX)
    s.settimeout(60)
    s.connect(sys.argv[1])
    f = s.makefile("rwb")


    def send(msg):
        f.write(json.dumps(msg).encode() + b"\n")
        f.flush()


    send({"type": TypeHello, "version": Version, "minVersion": MinVersion, "app": "control-probe", "stream": StreamControl})
    hello = json.loads(f.readline())
    out = {"hello": hello, "snapshots": {}, "answers": {}}
    requests = json.loads(sys.argv[2]) + [{"type": TypePing}]
    for i, req in enumerate(requests, 1):
        send({**req, "id": i})
    answered = 0
    while answered < len(requests):
        msg = json.loads(f.readline())
        if msg.get("id"):
            out["answers"][requests[msg["id"] - 1]["type"]] = msg
            answered += 1
        else:
            out["snapshots"][msg["type"]] = msg
    print(json.dumps(out))
  '';

  # Speaks the app's side of docs/gui-protocol.md through the command it's
  # given, without guest RAM, up to `ready`. Fails without a toplevel of
  # its first argument, or if a commit's pixels aren't zstd on the stream.
  guiProbe = pkgs.writers.writePython3Bin "gui-probe" {flakeIgnore = ["E501"];} ''
    import json
    import struct
    import subprocess
    import sys

    ${constants wire.gui}
    # COMMIT's encoding, in docs/gui-protocol.md's header.
    ENCODING_OFFSET = 19


    def read_exact(f, n):
        b = f.read(n)
        if len(b) != n:
            sys.exit(f"stream ended after {len(b)} of {n} bytes")
        return b


    want = sys.argv[1]
    p = subprocess.Popen(sys.argv[2:], stdin=subprocess.PIPE, stdout=subprocess.PIPE)
    hello = json.dumps({"type": "hello", "version": VERSION, "minVersion": MIN_VERSION, "app": "gui-probe", "guestRam": False}).encode()
    p.stdin.write(struct.pack(">BI", JSON, len(hello)) + hello)
    p.stdin.flush()
    toplevels, encodings = [], set()
    while True:
        typ, length = struct.unpack(">BI", read_exact(p.stdout, 5))
        payload = read_exact(p.stdout, length)
        if typ == COMMIT:
            encodings.add(payload[ENCODING_OFFSET])
        elif typ == JSON:
            msg = json.loads(payload)
            if msg.get("type") == "error":
                sys.exit("compositor error: " + msg.get("message", ""))
            if msg.get("type") == "toplevel":
                toplevels.append(msg["appId"])
            if msg.get("type") == "ready":
                break
    p.terminate()
    if want not in toplevels:
        sys.exit(f"no {want} toplevel in {toplevels}")
    if encodings - {ENCODING_ZSTD}:
        sys.exit(f"commits in encodings {encodings}, not only zstd's")
    print(json.dumps({"toplevels": toplevels, "encodings": sorted(encodings)}))
  '';
in
  pkgs.testers.runNixOSTest {
    name = "pocketnix-remote";

    nodes.remote = {
      imports = [self.nixosModules.remote];
      # Its options manual would rebuild the node for every option's text; the options-doc check renders them.
      documentation.nixos.enable = false;
      pocketnix.remote = {
        enable = true;
        user = "alice";
      };
      services.openssh = {
        enable = true;
        settings = {
          # What the app needs of a hardened sshd: `no` refuses streamlocal too.
          AllowTcpForwarding = "local";
          AllowStreamLocalForwarding = "local";
          PasswordAuthentication = false;
          KbdInteractiveAuthentication = false;
        };
      };
      users.users =
        lib.mapAttrs (_: uid: {
          inherit uid;
          isNormalUser = true;
          linger = true;
          openssh.authorizedKeys.keys = authorized;
        })
        users;
      environment.systemPackages = [cli pkgs.foot pkgs.iproute2];
      virtualisation.additionalPaths = [foreground];
      # The timezone is the user's to change, so that it not changing says something.
      security.polkit = {
        enable = true;
        extraConfig = ''
          polkit.addRule(function(action, subject) {
            if (action.id == "org.freedesktop.timedate1.set-timezone" && subject.user == "alice") {
              return polkit.Result.YES;
            }
          });
        '';
      };
      # foot needs one.
      fonts.packages = [pkgs.dejavu_fonts];
      virtualisation.memorySize = 1536;
    };

    nodes.client = {
      environment.systemPackages = [cli pkgs.openssh];
    };

    testScript = {nodes, ...}: ''
      import json
      import shlex

      # nix/wire.nix's agent constants by name, which include Python's TypeError.
      W = json.loads(${builtins.toJSON (builtins.toJSON agentNames)})
      IP = "${nodes.remote.networking.primaryIPAddress}"
      UIDS = ${builtins.toJSON users}


      def rundir(name):
          return f"/run/user/{UIDS[name]}"


      def user(name, cmd, **env):
          """cmd as that user, in a session's environment."""
          env = {"XDG_RUNTIME_DIR": rundir(name), "DBUS_SESSION_BUS_ADDRESS": f"unix:path={rundir(name)}/bus", **env}
          assign = " ".join(f"{k}={shlex.quote(v)}" for k, v in env.items())
          return f"runuser -u {name} -- env {assign} {cmd}"


      def tunnel(name, sock):
          """An ssh forward from the client to that user's agent socket, as the app's channels are."""
          client.succeed(
              f"systemd-run --unit=tunnel-{name} ssh -N -i /tmp/key -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null "
              f"-o ExitOnForwardFailure=yes -o StreamLocalBindUnlink=yes -L {sock}:{rundir(name)}/${remote.agentSocket} {name}@{IP}"
          )
          client.wait_for_file(sock)


      def control(sock, *requests):
          return json.loads(client.succeed(f"${controlProbe}/bin/control-probe {sock} {shlex.quote(json.dumps(list(requests)))}"))


      def exec_tab(sock, command):
          return client.succeed(f"${cli}/bin/pocketnix agent --connect unix:{sock} exec --command {shlex.quote(command)}")


      def gui(sock, app):
          # Until the client has its window.
          out = client.wait_until_succeeds(f"${guiProbe}/bin/gui-probe {app} ${cli}/bin/pocketnix agent --connect unix:{sock} gui", timeout=60)
          print(out)
          return json.loads(out)


      def no_tcp_listener():
          listening = remote.succeed("ss -tlnpH")
          for name in ("pocketnix-agent", "pocketnix-compo"):
              assert name not in listening, listening


      def refused_second_user(owner):
          """bob reaches none of owner's sockets: by the directories' modes, and past them by the agent's own admission."""
          agent = f"{rundir(owner)}/${remote.agentSocket}"
          ping = f"pocketnix agent --connect unix:{agent} ping"
          assert remote.succeed(f"stat -c %a {rundir(owner)}/${remote.dir}").strip() == "700"
          assert remote.succeed(f"stat -c %a {agent}").strip() == "600"
          remote.fail(user("bob", ping))
          remote.fail(user("bob", "pocketnix-guest host", POCKETNIX_GUEST_SOCKET=f"{rundir(owner)}/${remote.guestSocket}"))
          # Past the modes that normally stop it first, so what's tested is the listener.
          remote.succeed(f"chmod 711 {rundir(owner)} {rundir(owner)}/${remote.dir} && chmod 666 {agent}")
          remote.fail(user("bob", ping))
          remote.succeed(f"journalctl -q --no-pager -b _UID={UIDS[owner]} | grep -q 'refusing unix connection from uid {UIDS['bob']}'")
          remote.succeed(user(owner, ping))
          remote.succeed(f"chmod 700 {rundir(owner)} {rundir(owner)}/${remote.dir} && chmod 600 {agent}")


      start_all()
      remote.wait_for_unit("sshd.service")
      remote.wait_for_unit("pocketnix-agent.service", "alice")
      remote.wait_for_file("${rt "alice"}/${remote.agentSocket}")
      client.wait_for_unit("multi-user.target")
      client.succeed("install -m 600 ${snakeOilPrivateKey} /tmp/key")

      with subtest("the module's config keeps the machine out of the phone's hands"):
          cfg = json.loads(remote.succeed("cat /etc/pocketnix/agent.json"))
          print(cfg)
          assert cfg["forwardOffers"]["enable"] is False, cfg
          assert cfg["power"]["wakeLocks"]["enable"] is False, cfg
          assert cfg["host"]["timeZone"] is False, cfg
          assert cfg["updates"] == {"disabled": True}, cfg
          assert "managed" not in cfg and "user" not in cfg, cfg
          assert cfg["gui"]["enable"] is True, cfg

      with subtest("only the module's user gets the services"):
          remote.wait_for_unit("default.target", "bob")
          remote.fail(user("bob", "systemctl --user is-active pocketnix-agent.service"))
          remote.fail(user("bob", "systemctl --user is-active pocketnix-wayland.socket"))
          remote.fail("test -e ${rt "bob"}/${remote.dir}")

      with subtest("the agent is reached through sshd's streamlocal forwarding"):
          tunnel("alice", "/tmp/a.sock")
          out = control("/tmp/a.sock")
          print("features:", out["hello"]["features"])
          assert W["FeatureHostFS"] not in out["hello"]["features"], out["hello"]
          for feature in ("control", "terminal", "gui", "forward", "files", "host", "managed", "notify", "clipboard"):
              assert feature in out["hello"]["features"], out["hello"]

      with subtest("a pty runs as the user and echoes"):
          out = exec_tab("/tmp/a.sock", "id -un; echo pty-$((6*7))")
          assert "alice" in out and "pty-42" in out, out

      with subtest("a tab has the compositor's display and the agent's socket"):
          out = exec_tab("/tmp/a.sock", 'printf "wayland:%s guest:%s\n" "$WAYLAND_DISPLAY" "$POCKETNIX_GUEST_SOCKET"; pocketnix-guest host')
          assert "wayland:${remote.waylandDisplay} guest:${rt "alice"}/${remote.guestSocket}" in out, out
          assert '"connected"' in out, out

      with subtest("the user's own ssh session finds the agent's socket, and keeps its own display"):
          session = client.succeed(f"ssh -n -i /tmp/key -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null alice@{IP} 'echo \"guest:$POCKETNIX_GUEST_SOCKET wayland:$WAYLAND_DISPLAY\"'")
          assert session.strip() == "guest:${rt "alice"}/${remote.guestSocket} wayland:", session

      with subtest("reclaim, power and update requests are refused as disabled"):
          answers = control(
              "/tmp/a.sock",
              {"type": W["TypeReclaim"]},
              {"type": W["TypePoweroff"]},
              {"type": W["TypeReboot"]},
              {"type": W["TypeUpdateCheck"]},
              {"type": W["TypeUpdateApply"]},
              {"type": W["TypeSwitchGeneration"], "generation": 1},
          )["answers"]
          assert len(answers) == 7, answers
          for typ, answer in answers.items():
              if typ != W["TypePing"]:
                  assert answer["type"] == W["TypeError"] and answer["code"] == W["CodeDisabled"], answer

      with subtest("a host-state push leaves the timezone alone"):
          # It can change: this proves the user is allowed to.
          remote.succeed(user("alice", "timedatectl --no-ask-password set-timezone Europe/Copenhagen"))
          client.succeed(
              "systemd-run --unit=host-state ${cli}/bin/pocketnix agent --connect unix:/tmp/a.sock "
              + """host-state '{"timeZone":"Asia/Tokyo","online":true}'"""
          )
          remote.wait_until_succeeds(user("alice", "pocketnix-guest host", POCKETNIX_GUEST_SOCKET="${rt "alice"}/${remote.guestSocket}") + " | grep -q Asia/Tokyo", timeout=30)
          zone = remote.succeed("timedatectl show -p Timezone --value").strip()
          assert zone == "Europe/Copenhagen", zone
          client.succeed("systemctl stop host-state")

      with subtest("an inhibitor on the machine doesn't keep the phone awake"):
          remote.succeed("systemd-run --unit=inhibit systemd-inhibit --what=sleep --who=remote-test --why=test --mode=block ${pkgs.coreutils}/bin/sleep infinity")
          remote.wait_until_succeeds("systemd-inhibit --list --no-pager | grep -q remote-test", timeout=30)
          wake = control("/tmp/a.sock")["snapshots"][W["TypeWake"]]
          assert wake["held"] is False and not wake.get("holders"), wake

      with subtest("the machine's listeners aren't offered"):
          remote.succeed(user("alice", "systemd-run --user --unit=listener ${pkgs.python3}/bin/python3 -m http.server --bind 127.0.0.1 18080"))
          remote.wait_for_open_port(18080)
          ports = control("/tmp/a.sock")["snapshots"][W["TypePortListeners"]]
          assert not ports.get("listeners"), ports

      with subtest("the gui stream reaches the compositor, and shows a remote's foot in zstd"):
          remote.succeed(user("alice", "systemd-run --user --unit=foot -E WAYLAND_DISPLAY=${remote.waylandDisplay} foot"))
          remote.wait_until_succeeds(user("alice", "systemctl --user is-active pocketnix-compositor.service"), timeout=30)
          remote.wait_until_succeeds(user("alice", "systemctl --user is-active pocketnix-clipboard.service"), timeout=30)
          remote.wait_until_succeeds(user("alice", "systemctl --user is-active foot.service"), timeout=30)
          out = gui("/tmp/a.sock", "foot")
          assert out["encodings"] == [${toString (lib.findFirst (e: e.name == "ENCODING_ZSTD") null (lib.concatMap (g: g.entries) (lib.attrValues wire.gui))).value}], out

      with subtest("a second local user can't connect"):
          refused_second_user("alice")

      with subtest("the agent listens on no TCP address"):
          execstart = remote.succeed(user("alice", "systemctl --user show -P ExecStart pocketnix-agent.service"))
          assert "unix:" in execstart and "tcp:" not in execstart, execstart
          no_tcp_listener()

      with subtest("a copy for a user whose services run refuses, and leaves them serving"):
          remote.fail(user("alice", "timeout 30 ${foreground}"))
          control("/tmp/a.sock")

      with subtest("the foreground agent: a pty, its display, and the same admission"):
          def start_foreground():
              remote.succeed(f"systemd-run --unit=fg --uid=carol -p KillMode=process --setenv=XDG_RUNTIME_DIR={rundir('carol')} ${foreground}")
              remote.wait_for_file("${rt "carol"}/${remote.agentSocket}")
              remote.wait_until_succeeds(user("carol", "pocketnix agent --connect unix:${rt "carol"}/${remote.agentSocket} ping"), timeout=30)

          start_foreground()
          tunnel("carol", "/tmp/c.sock")
          out = exec_tab("/tmp/c.sock", "id -un; echo pty-$((6*7))")
          assert "carol" in out and "pty-42" in out, out
          out = exec_tab("/tmp/c.sock", "grep SigIgn /proc/self/status")
          # Ctrl-C and Ctrl-\ in a tab: a script's background jobs start with them ignored.
          ignored = int(out.split()[1], 16)
          assert ignored & 0b110 == 0, out
          refused_second_user("carol")
          no_tcp_listener()
          remote.fail("tr '\\0' ' ' < /proc/$(pgrep -u carol -x pocketnix-agent)/cmdline | grep -q tcp:")
          # The foreground compositor admits the agent by uid, as the service does.
          remote.succeed(user("carol", "systemd-run --user --unit=foot -E WAYLAND_DISPLAY=${remote.waylandDisplay} foot"))
          remote.wait_until_succeeds(user("carol", "systemctl --user is-active foot.service"), timeout=30)
          gui("/tmp/c.sock", "foot")
          # The script restarts the bridge until the compositor it started has come up.
          remote.wait_until_succeeds("pgrep -u carol -x pocketnix-guest", timeout=30)
          answers = control("/tmp/c.sock", {"type": W["TypeReclaim"]}, {"type": W["TypePoweroff"]}, {"type": W["TypeUpdateApply"]})["answers"]
          for typ in (W["TypeReclaim"], W["TypePoweroff"], W["TypeUpdateApply"]):
              assert answers[typ]["code"] == W["CodeDisabled"], answers[typ]

      with subtest("a second foreground copy refuses and leaves the first alone"):
          remote.fail(user("carol", "timeout 30 ${foreground}"))
          control("/tmp/c.sock")

      with subtest("an interrupt takes everything down with it"):
          remote.succeed("systemctl kill -s INT --kill-whom=main fg")
          remote.wait_until_fails("systemctl is-active fg.service")
          remote.wait_until_fails("pgrep -u carol -x pocketnix-agent")
          remote.wait_until_fails("pgrep -u carol -x pocketnix-compo")
          remote.succeed("systemctl reset-failed fg.service")

      with subtest("the sockets a killed run left don't stop the next"):
          start_foreground()
          remote.succeed("systemctl kill -s KILL --kill-whom=all fg")
          remote.wait_until_fails("pgrep -u carol -x pocketnix-agent")
          remote.succeed("test -S ${rt "carol"}/${remote.agentSocket}")
          remote.succeed("systemctl reset-failed fg.service")
          start_foreground()
          # A new ssh channel per stream: the tunnel listens on, and reaches the new agent.
          out = exec_tab("/tmp/c.sock", "echo pty-$((6*7))")
          assert "pty-42" in out, out
    '';
  }
