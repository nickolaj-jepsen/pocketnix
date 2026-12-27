# `pocketnix.guest.sandbox` as a guest's user has it: what a command inside can't reach, each thing
# first shown to be there outside, and what happens to the changes it made.
{
  pkgs,
  self,
}: let
  inherit (pkgs) lib;
  wire = import ./wire.nix;
  guestSocket = (wire.values wire.paths.sockets).GuestSocket;
  python = lib.getExe pkgs.python3;
  # Runs a command on a terminal of its own, answering each text it waits for, and passes its status on.
  drive = pkgs.writers.writePython3Bin "drive" {} ''
    import json
    import os
    import pty
    import sys

    steps = json.loads(sys.argv[1])
    pid, fd = pty.fork()
    if pid == 0:
        os.execvp(sys.argv[2], sys.argv[2:])
    seen = b""
    while True:
        try:
            data = os.read(fd, 4096)
        except OSError:
            break
        if not data:
            break
        seen += data
        sys.stdout.buffer.write(data)
        if steps and steps[0][0].encode() in seen:
            seen = seen.split(steps[0][0].encode(), 1)[1]
            os.write(fd, steps.pop(0)[1].encode())
    if steps:
        sys.exit(f"never saw {steps[0][0]!r}")
    sys.exit(os.waitstatus_to_exitcode(os.waitpid(pid, 0)[1]))
  '';
in
  pkgs.testers.runNixOSTest {
    name = "pocketnix-sandbox";

    nodes.web = {nodes, ...}: {
      networking.firewall = {
        allowedTCPPorts = [80];
        allowedUDPPorts = [53];
      };
      services.nginx = {
        enable = true;
        virtualHosts.default.locations."/".return = ''200 "from web, for $host"'';
      };
      services.dnsmasq = {
        enable = true;
        resolveLocalQueries = false;
        settings = {
          no-resolv = true;
          address = ["/allowed.test/${nodes.web.networking.primaryIPAddress}" "/refused.test/${nodes.web.networking.primaryIPAddress}" "/loop.test/127.0.0.1"];
        };
      };
    };

    nodes.phone = {nodes, ...}: {
      imports = [self.nixosModules.default];
      # Its options manual would rebuild the node for every option's text; the options-doc check renders them.
      documentation.nixos.enable = false;
      pocketnix.guest = {
        enable = true;
        avf.enable = false;
        user = "alice";
        # The agent's prune after boot would collect the programs this script runs.
        updates.keepGenerations = null;
        sandbox = {
          enable = true;
          profiles.open = {
            network.allowedHosts = ["allowed.test" "loop.test"];
            environment.fromFiles.TOKEN = ".token";
            environment.set.SET = "by-profile";
            home = {
              copy = [".copied"];
              readOnly = ["reads"];
              writable = ["writes"];
            };
          };
        };
      };
      users.users.alice = {
        isNormalUser = true;
        uid = 1000;
        extraGroups = ["wheel"];
      };
      security.sudo.wheelNeedsPassword = false;
      networking.nameservers = [nodes.web.networking.primaryIPAddress];
      # It brings QEMU's nameserver, which answers nothing here, and the proxy's resolver waits for it.
      networking.dhcpcd.enable = false;
      environment.systemPackages = [pkgs.git pkgs.curl drive];
      # What loop.test would lead to.
      systemd.services.loop = {
        wantedBy = ["multi-user.target"];
        serviceConfig.ExecStart = "${python} -m http.server --bind 127.0.0.1 --directory ${pkgs.writeTextDir "index.html" "from this machine"} 80";
      };
    };

    testScript = {nodes, ...}: ''
      import json
      import shlex

      WEB = "${nodes.web.networking.primaryIPAddress}"
      SOCKETS = ["${guestSocket}", "/run/user/1000/bus", "/nix/var/nix/daemon-socket/socket"]
      STATE = "/home/alice/.local/state/pocketnix-sandbox"


      def alice(command, directory="app"):
          return f"runuser -l alice -c {shlex.quote(f'cd ~/{directory} && {command}')}"


      def outside(command, directory="app"):
          return phone.succeed(alice(command, directory))


      def sandbox(command, profile="default", directory="app"):
          """Runs a shell command in a sandbox without a terminal; its output and the sandbox's."""
          status, out = phone.execute(alice(f"pocketnix-sandbox run --profile {profile} -- sh -c {shlex.quote(command)} </dev/null 2>&1", directory))
          print(out)
          assert status == 0, (status, out)
          return out


      def settle(what, directory="app"):
          return outside(f"pocketnix-sandbox {what} 2>&1", directory)


      def sessions():
          return phone.succeed(f"ls {STATE}").split()


      start_all()
      web.wait_for_unit("nginx.service")
      phone.wait_for_unit("pocketnix-agent.service")
      phone.wait_for_unit("user@1000.service")
      phone.wait_for_file("${guestSocket}")
      phone.wait_for_open_port(80, "127.0.0.1")
      phone.wait_until_succeeds("curl -sSf http://allowed.test | grep -q 'from web'", timeout=60)

      phone.succeed(alice("""
          git config --global user.name alice && git config --global user.email alice@example.org
          mkdir app reads writes && echo s3cret-token > .token
          echo original | tee .copied reads/file > /dev/null
          cd app && git init -q && mkdir src && echo one > src/edited && echo two > deleted && echo three > kept
          echo '*.o' > .gitignore && git add -A && git commit -qm first
      """, "."))
      HEAD = outside("git rev-parse HEAD")

      with subtest("the project is as it was until apply, which brings an edit, a new file and a deletion"):
          out = sandbox("echo changed > src/edited; echo new > src/created; rm deleted; cat src/edited")
          assert "3 files changed in ~/app" in out, out
          assert outside("cat src/edited; git status --porcelain") == "one\n"
          patch = settle("diff")
          assert "+changed" in patch and "-two" in patch, patch
          assert outside("cat src/edited; git status --porcelain") == "one\n"
          settle("apply")
          assert outside("git status --porcelain | sort") == " D deleted\n M src/edited\n?? src/created\n"
          assert outside("cat src/edited src/created") == "changed\nnew\n"
          assert sessions() == []
          outside("git add -A && git commit -qm second")
          HEAD = outside("git rev-parse HEAD")

      with subtest("discard leaves nothing"):
          sandbox("echo changed > kept")
          [kept] = sessions()
          settle(f"discard {kept}")
          assert sessions() == []
          assert outside("cat kept; git status --porcelain") == "three\n"

      with subtest("a sandbox that changed nothing leaves nothing"):
          sandbox("cat kept")
          assert sessions() == []

      with subtest("what changed in the project meanwhile is refused, and kept"):
          sandbox("echo inside > kept; echo inside > src/created")
          outside("echo outside > kept")
          status, out = phone.execute(alice("pocketnix-sandbox apply 2>&1"))
          assert status == 1 and "\n  kept" in out and "src/created" not in out, (status, out)
          assert outside("cat kept src/created") == "outside\nnew\n"
          assert len(sessions()) == 1
          settle("discard")
          outside("git checkout -q .")

      with subtest("the guest's socket, the session bus and the Nix daemon are outside"):
          for socket in SOCKETS:
              outside(f"test -S {socket}")
              sandbox(f"test ! -e {socket}")
          sandbox("test -z \"$DBUS_SESSION_BUS_ADDRESS$POCKETNIX_GUEST_SOCKET\" && ! systemctl --user status")
          # Without a daemon Nix makes itself a store in the sandbox's home.
          store_info = "nix --extra-experimental-features nix-command store info 2>&1"
          assert "Store URL: daemon" in outside(store_info)
          assert "Store URL: daemon" not in sandbox(store_info)

      with subtest("no root, and no new privileges"):
          assert outside("sudo -n id -u") == "0\n"
          sandbox("! sudo -n id -u")
          assert "NoNewPrivs:\t1" in sandbox("grep NoNewPrivs /proc/self/status")

      with subtest("no vsock, and no other process"):
          vsock = "python3 -c 'import socket; socket.socket(socket.AF_VSOCK, socket.SOCK_STREAM)'".replace("python3", "${python}")
          outside(vsock)
          assert "Address family not supported" in sandbox(f"{vsock} || true")
          agent = phone.succeed("systemctl show -P MainPID pocketnix-agent").strip()
          outside(f"test -e /proc/{agent}")
          assert "pocketnix-agent" not in sandbox(f"test ! -e /proc/{agent}; cat /proc/[0-9]*/comm")

      with subtest("a directory the caller has open is no way out"):
          reads = "cat /proc/self/fd/7/.token"
          assert "s3cret" in outside(f"exec 7<~ && {reads}")
          out = outside(f"exec 7<~ && pocketnix-sandbox run -- sh -c '{reads} || echo refused' </dev/null 2>&1")
          assert "s3cret" not in out and "refused" in out, out

      with subtest("the network is the allowed hosts"):
          for url, text in (("http://refused.test", "from web"), (f"http://{WEB}", "from web"), ("http://loop.test", "from this machine")):
              assert text in outside(f"curl -sSf {url}"), url
          assert "from web, for allowed.test" in sandbox("curl -sS http://allowed.test", "open")
          out = sandbox("curl -sS http://refused.test", "open")
          assert "from web" not in out and "refused hosts: refused.test:80 (1)" in out, out
          out = sandbox("curl -sS http://loop.test", "open")
          assert "from this machine" not in out and "loop.test:80 (1)" in out, out
          # Past the proxy there is no way out.
          sandbox(f"! curl -sS --max-time 10 --noproxy '*' http://{WEB}", "open")
          out = sandbox("curl -sS http://allowed.test")
          assert "from web" not in out and "refused hosts: allowed.test:80 (1)" in out, out

      with subtest("the home is the sandbox's own, but for what the profile names"):
          sandbox("test ! -e ~/.gitconfig && test ! -e ~/.token && test ! -e ~/reads && touch ~/stray")
          outside("test ! -e ~/stray")
          out = sandbox("echo more >> ~/.copied; cat ~/.copied; cat ~/reads/file; ! touch ~/reads/new; ! sh -c 'echo x > ~/reads/file'; echo \"$SET\" > ~/writes/file", "open")
          assert "original\nmore\noriginal\n" in out, out
          assert outside("cat ~/.copied ~/reads/file ~/writes/file; ls ~/reads") == "original\noriginal\nby-profile\nfile\n"

      with subtest("ignored files are left out and counted"):
          out = sandbox("touch a.o src/b.o; echo '*.log' >> .gitignore; touch c.log")
          assert "1 file changed" in out and "left out: 3 ignored files" in out, out
          settle("apply")
          assert outside("git status --porcelain --ignored") == " M .gitignore\n"
          outside("git checkout -q .")

      with subtest("a commit in a linked work tree works, and leaves the real refs alone"):
          outside("git worktree add -q ../linked")
          refs = outside("git for-each-ref")
          out = sandbox("git config user.name a; git config user.email a@example.org; echo linked > file && git add file && git commit -qm inside && git log --oneline | wc -l", directory="linked")
          assert out.startswith("3\n") and "A  file" in out, out
          assert outside("git for-each-ref") == refs
          assert outside("git rev-parse HEAD", "linked") == HEAD
          settle("apply", "linked")
          assert outside("git status --porcelain", "linked") == "?? file\n"

      with subtest("a mount inside the project is refused by name"):
          phone.succeed("mkdir /home/alice/app/mounted && mount -t tmpfs none /home/alice/app/mounted")
          status, out = phone.execute(alice("pocketnix-sandbox run true 2>&1"))
          assert status == 125 and "/home/alice/app/mounted" in out, (status, out)
          phone.succeed("umount /home/alice/app/mounted && rmdir /home/alice/app/mounted")


      def drive(steps, command):
          # less stops to ask on a terminal it doesn't know.
          return outside(f"TERM=xterm timeout 120 drive {shlex.quote(json.dumps(steps))} pocketnix-sandbox run -- {command}")


      with subtest("on a terminal, the answer applies"):
          out = drive([["[v]iew", "a\n"]], "sh -c 'echo asked > kept'")
          assert "applied 1 change" in out, out
          assert outside("cat kept") == "asked\n"
          assert sessions() == []

      with subtest("Ctrl-C is the command's, and an interactive shell leaves the terminal to the question"):
          out = drive([["ready", "\x03"], ["[v]iew", "a\n"]], "sh -c 'trap \"echo caught > kept\" INT; echo ready; until grep -q caught kept; do sleep 0.1; done; echo went-on'")
          assert "went-on" in out, out
          assert outside("cat kept") == "caught\n"
          out = drive([["$ ", "echo shell > kept\n"], ["$ ", "exit\n"], ["[v]iew", "a\n"]], "env PS1='$ ' bash --norc -i")
          assert outside("cat kept") == "shell\n"
          # Through the pager, and back to the question.
          out = drive([["[v]iew", "v\n"], ["index ", "q"], ["[v]iew", "a\n"]], "sh -c 'seq 200 > kept; echo paged > src/created'")
          assert "applied 2 changes" in out, out
          outside("git checkout -q .")

      with subtest("the token is in the environment, and in no command line or file"):
          phone.succeed("systemd-run --expand-environment=no --unit=running --uid=alice -p WorkingDirectory=/home/alice/app -p KillMode=process -E HOME=/home/alice "
              + "-E PATH=/run/current-system/sw/bin pocketnix-sandbox run --profile open -- "
              + "sh -c 'sleep 424242 & echo ''${#TOKEN} > started; exec sleep 434343'")
          phone.wait_until_succeeds(f"grep -x 12 {STATE}/*/upper/started", timeout=30)
          phone.succeed("pgrep -fx 'sleep 424242' && pgrep -fx 'sleep 434343'")
          # The brackets keep the pattern from finding itself.
          phone.fail("grep -l 's3cret-toke[n]' /proc/[0-9]*/cmdline")
          assert phone.succeed("grep -rl 's3cret-toke[n]' /home/alice") == "/home/alice/.token\n"

      with subtest("a running session is refused, and one whose run was killed is kept and applies"):
          assert "running" in settle("list")
          for what in ("diff", "apply", "discard"):
              status, out = phone.execute(alice(f"pocketnix-sandbox {what} 2>&1"))
              assert status == 1 and "still running" in out, (what, status, out)
          phone.succeed("systemctl kill --kill-whom=main --signal=KILL running.service")
          phone.wait_until_fails("pgrep -fx 'sleep 4[23]4[23]4[23]'", timeout=30)
          assert "kept" in settle("list")
          settle("apply")
          assert outside("cat started") == "12\n"
          assert sessions() == []

      with subtest("a closed tab ends the sandbox and keeps the session"):
          phone.succeed("systemd-run --expand-environment=no --unit=closed --uid=alice -p WorkingDirectory=/home/alice/app -p KillMode=process -E HOME=/home/alice "
              + "-E PATH=/run/current-system/sw/bin pocketnix-sandbox run -- sh -c 'sleep 424242 & echo closed > started; exec sleep 434343'")
          phone.wait_until_succeeds(f"grep -x closed {STATE}/*/upper/started", timeout=30)
          phone.succeed("systemctl kill --kill-whom=main --signal=HUP closed.service")
          phone.wait_until_fails("pgrep -fx 'sleep 4[23]4[23]4[23]'", timeout=30)
          # The run keeps its session a little longer than its processes.
          phone.wait_until_succeeds(alice("pocketnix-sandbox list | grep -w kept"), timeout=30)
          settle("apply")
          assert outside("cat started") == "closed\n"
    '';
  }
