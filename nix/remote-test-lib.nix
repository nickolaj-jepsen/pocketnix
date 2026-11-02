# What the remote machine's NixOS tests share: the app's side of the agent and
# of the compositor, and the test script's helpers.
{
  pkgs,
  self,
}: let
  inherit (pkgs) lib;
  inherit (import (pkgs.path + "/nixos/tests/ssh-keys.nix") pkgs) snakeOilPrivateKey snakeOilPublicKey;
  system = pkgs.stdenv.hostPlatform.system;
  cli = self.packages.${system}.pocketnix-cli;
  # By its store path: a user's profile may not have it, and that mustn't pass for a refusal.
  guest = "${self.packages.${system}.pocketnix-remote}/bin/pocketnix-guest";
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
  # Prints the toplevels, the commits' encodings and the app list's ids.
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
    toplevels, encodings, apps = [], set(), []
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
            if msg.get("type") == "apps":
                apps = [e["id"] for e in msg["apps"]]
            if msg.get("type") == "ready":
                break
    p.terminate()
    if want not in toplevels:
        sys.exit(f"no {want} toplevel in {toplevels}")
    if encodings - {ENCODING_ZSTD}:
        sys.exit(f"commits in encodings {encodings}, not only zstd's")
    print(json.dumps({"toplevels": toplevels, "encodings": sorted(encodings), "apps": apps}))
  '';
in {
  inherit cli remote snakeOilPrivateKey;
  # As the app's key would be authorized: `permitopen` can't name a socket, and
  # any `permitopen` refuses every streamlocal channel.
  authorized = ["restrict,port-forwarding ${snakeOilPublicKey}"];
  # The test script's top. Wants nodes `remote` and `client`, and `IP` and `UIDS`.
  pythonHelpers = ''
    import json
    import shlex

    # nix/wire.nix's agent constants by name, which include Python's TypeError.
    W = json.loads(${builtins.toJSON (builtins.toJSON agentNames)})


    # wait_for_unit with a user fails, not waits, while that user's manager has no bus yet.
    def manager_up(name):
        remote.wait_for_unit(f"user@{UIDS[name]}.service")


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
        remote.fail(user("bob", "${guest} host", POCKETNIX_GUEST_SOCKET=f"{rundir(owner)}/${remote.guestSocket}"))
        # Past the modes that normally stop it first, so what's tested is the listener.
        remote.succeed(f"chmod 711 {rundir(owner)} {rundir(owner)}/${remote.dir} && chmod 666 {agent}")
        remote.fail(user("bob", ping))
        remote.succeed(f"journalctl -q --no-pager -b _UID={UIDS[owner]} | grep -q 'refusing unix connection from uid {UIDS['bob']}'")
        remote.succeed(user(owner, ping))
        remote.succeed(f"chmod 700 {rundir(owner)} {rundir(owner)}/${remote.dir} && chmod 600 {agent}")




    def kept_off(cfg):
        """A remote's config keeps the machine out of the phone's hands."""
        print(cfg)
        assert cfg["forwardOffers"]["enable"] is False, cfg
        assert cfg["power"]["wakeLocks"]["enable"] is False, cfg
        assert cfg["host"]["timeZone"] is False, cfg
        assert cfg["updates"] == {"disabled": True}, cfg
        assert "managed" not in cfg and "user" not in cfg, cfg
        assert cfg["gui"]["enable"] is True, cfg


    def refuses_disabled(sock):
        """Reclaim, power and update requests answer `disabled`."""
        answers = control(
            sock,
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


    def shows_foot(name, sock, program="foot"):
        """foot, started on the remote as that user, reaches the gui stream in zstd."""
        remote.succeed(user(name, f"systemd-run --user --unit=foot -E WAYLAND_DISPLAY=${remote.waylandDisplay} {program}"))
        remote.wait_until_succeeds(user(name, "systemctl --user is-active pocketnix-compositor.service"), timeout=30)
        remote.wait_until_succeeds(user(name, "systemctl --user is-active pocketnix-clipboard.service"), timeout=30)
        remote.wait_until_succeeds(user(name, "systemctl --user is-active foot.service"), timeout=30)
        out = gui(sock, "foot")
        assert out["encodings"] == [${toString (lib.findFirst (e: e.name == "ENCODING_ZSTD") null (lib.concatMap (g: g.entries) (lib.attrValues wire.gui))).value}], out
        return out
  '';
}
