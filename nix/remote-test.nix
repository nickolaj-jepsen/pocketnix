# A remote machine, reached from a client node as the app reaches it: every
# agent stream an ssh streamlocal channel to the agent's unix socket. Covers
# nixosModules.remote, then the same through `nix run .#remote-agent`'s program.
{
  pkgs,
  self,
}: let
  inherit (pkgs) lib;
  t = import ./remote-test-lib.nix {inherit pkgs self;};
  inherit (t) cli remote;
  foreground = self.apps.${pkgs.stdenv.hostPlatform.system}.remote-agent.program;
  users = {
    # nixosModules.remote's.
    alice = 1000;
    # Has a manager of its own, but must get no agent, and reach none.
    bob = 1001;
    # Runs the foreground agent.
    carol = 1002;
  };
  rt = name: "/run/user/${toString users.${name}}";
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
          openssh.authorizedKeys.keys = t.authorized;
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
      # The shells the hook subtests run, besides bash.
      programs.zsh.enable = true;
      programs.fish.enable = true;
      specialisation.starship.configuration.programs.starship.enable = true;
      specialisation.hooks-off.configuration.pocketnix.remote.terminal.shellIntegration = false;
    };

    nodes.client = {
      environment.systemPackages = [cli pkgs.openssh];
    };

    testScript = {nodes, ...}: ''
      IP = "${nodes.remote.networking.primaryIPAddress}"
      UIDS = ${builtins.toJSON users}
      ${t.pythonHelpers}

      start_all()
      remote.wait_for_unit("sshd.service")
      manager_up("alice")
      remote.wait_for_unit("pocketnix-agent.service", "alice")
      remote.wait_for_file("${rt "alice"}/${remote.agentSocket}")
      client.wait_for_unit("multi-user.target")
      client.succeed("install -m 600 ${t.snakeOilPrivateKey} /tmp/key")

      with subtest("the module's config keeps the machine out of the phone's hands"):
          kept_off(json.loads(remote.succeed("cat /etc/pocketnix/agent.json")))

      with subtest("only the module's user gets the services"):
          manager_up("bob")
          remote.wait_for_unit("default.target", "bob")
          remote.fail(user("bob", "systemctl --user is-active pocketnix-agent.service"))
          remote.fail(user("bob", "systemctl --user is-active pocketnix-wayland.socket"))
          remote.fail("test -e ${rt "bob"}/${remote.dir}")

      with subtest("the agent is reached through sshd's streamlocal forwarding"):
          tunnel("alice", "/tmp/a.sock")
          out = control("/tmp/a.sock")
          print("features:", out["hello"]["features"])
          assert W["FeatureHostFS"] not in out["hello"]["features"], out["hello"]
          for feature in ("control", "terminal", "gui", "forward", "files", "host", "managed", "notify", "clipboard", "watch"):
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

      with subtest("the app's question finds the agent's socket, through a real session and without one's variable"):
          # SshDialer's SOCKET_QUESTION, the app's way to the socket on a record without a path: keep the two the same.
          import shlex
          question = r"""sh -c 'echo "''${XDG_RUNTIME_DIR:-/run/user/$(id -u)}"'"""
          for command in (question, "env -u XDG_RUNTIME_DIR " + question):
              answer = client.succeed(f"ssh -n -i /tmp/key -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null alice@{IP} {shlex.quote(command)}").strip()
              assert answer + "/${remote.agentSocket}" == "${rt "alice"}/${remote.agentSocket}", answer

      ${builtins.readFile ./shell-hooks-test.py}


      def run_shell(command, text):
          return client.succeed(f"{A_CLI} exec --command {shlex.quote(command)} --input $'{text}'")


      A_CLI = "${cli}/bin/pocketnix agent --connect unix:/tmp/a.sock"
      SHELLS = ["bash", "zsh", "fish"]
      PACKAGE = "${nodes.remote.pocketnix.remote.package}"
      remote.succeed(user("alice", "touch /home/alice/.zshrc"))

      with subtest("an interactive bash, zsh and fish report the directory and mark prompts and output"):
          for shell in SHELLS:
              out = shell_bytes(run_shell, shell)
              assert reports(out), (shell, out)

      with subtest("outside the app's sessions, bash and zsh print no OSC 7 or 133: no tab, or a dumb terminal"):
          for shell in ["bash", "zsh"]:
              for env in ("-u POCKETNIX_TAB", "TERM=dumb"):
                  out = shell_bytes(run_shell, shell, env=env)
                  assert silent(out), (shell, env, out)

      with subtest("with the hooks off, bash and zsh print no OSC 7 or 133, and sourcing the packaged file brings them back"):
          remote.succeed("${nodes.remote.system.build.toplevel}/specialisation/hooks-off/bin/switch-to-configuration test")
          for shell in ["bash", "zsh"]:
              out = shell_bytes(run_shell, shell)
              assert silent(out), (shell, out)
              # The line docs/getting-started.md gives, with the package's store path in place of the profile's.
              # A prompt command that ends its own list is what the bash hook joins onto.
              before = "PROMPT_COMMAND=true\\;\\r" if shell == "bash" else ""
              FILE = f"{PACKAGE}/share/pocketnix/shell-integration/pocketnix.{shell}"
              out = shell_bytes(run_shell, shell, setup=f"{before}[ -r {FILE} ] && source {FILE}\\r")
              assert reports(out), (shell, out)

      with subtest("a prompt framework keeps its prompt and the hooks still report"):
          remote.succeed("${nodes.remote.system.build.toplevel}/specialisation/starship/bin/switch-to-configuration test")
          for shell in SHELLS:
              out = shell_bytes(run_shell, shell)
              assert reports(out), (shell, out)
              assert STARSHIP_PROMPT in out, (shell, out)
          remote.succeed("${nodes.remote.system.build.toplevel}/bin/switch-to-configuration test")

      with subtest("reclaim, power and update requests are refused as disabled"):
          refuses_disabled("/tmp/a.sock")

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

      with subtest("a watching phone gets notifications and isn't an app"):
          guest = lambda cmd: user("alice", f"pocketnix-guest {cmd}", POCKETNIX_GUEST_SOCKET="${rt "alice"}/${remote.guestSocket}")
          # The agent may still hold the last control stream.
          remote.wait_until_fails(guest("notify 'nobody there'"), timeout=30)
          client.succeed(f"systemd-run --unit=watching sh -c '{A_CLI} events --watch > /tmp/watched'")
          # Refused until the watch stream is connected.
          remote.wait_until_succeeds(guest("notify --title build 'all done'"), timeout=30)
          client.wait_until_succeeds("grep '\"title\":\"build\"' /tmp/watched | grep '\"body\":\"all done\"' >/dev/null", timeout=30)
          remote.fail(guest("open https://nixos.org"))
          assert json.loads(remote.succeed(guest("host")))["connected"] is False
          client.succeed("systemctl stop watching")

      with subtest("an inhibitor on the machine doesn't keep the phone awake"):
          remote.succeed("systemd-run --unit=inhibit systemd-inhibit --what=sleep --who=remote-test --why=test --mode=block ${pkgs.coreutils}/bin/sleep infinity")
          remote.wait_until_succeeds("systemd-inhibit --list --no-pager | grep -q remote-test", timeout=30)
          wake = control("/tmp/a.sock")["snapshots"][W["TypeWake"]]
          assert wake["held"] is False and not wake.get("holders"), wake

      # This build has no port watcher, so an empty snapshot alone says little: kept_off's
      # config assertion and remote-config's are what hold offers off.
      with subtest("with a port open, the snapshot of a build without a port watcher offers nothing"):
          remote.succeed(user("alice", "systemd-run --user --unit=listener ${pkgs.python3}/bin/python3 -m http.server --bind 127.0.0.1 18080"))
          remote.wait_for_open_port(18080)
          ports = control("/tmp/a.sock")["snapshots"][W["TypePortListeners"]]
          assert ports["ports"] == [], ports

      with subtest("the gui stream reaches the compositor, and shows a remote's foot in zstd"):
          shows_foot("alice", "/tmp/a.sock")

      with subtest("a second local user can't connect"):
          refused_second_user("alice")

      with subtest("the agent listens on no TCP address"):
          execstart = remote.succeed(user("alice", "systemctl --user show -P ExecStart pocketnix-agent.service"))
          assert "unix:" in execstart and "tcp:" not in execstart, execstart
          no_tcp_listener()

      with subtest("a copy for a user whose services run refuses, and leaves them serving"):
          remote.fail(user("alice", "timeout 30 ${foreground}"))
          control("/tmp/a.sock")

      with subtest("the foreground agent refuses a runtime directory that isn't the user's alone"):
          for mode, owner in (("755", "carol"), ("700", "root")):
              remote.succeed(f"install -d -m {mode} -o {owner} /tmp/rt")
              status, out = remote.execute(user("carol", "timeout 30 ${foreground} 2>&1", XDG_RUNTIME_DIR="/tmp/rt"))
              assert status == 1 and "XDG_RUNTIME_DIR" in out, (status, out)
              remote.fail("test -e /tmp/rt/${remote.dir}")
              remote.succeed("rm -rf /tmp/rt")

      with subtest("the foreground agent ends when asked to listen on TCP, rather than retrying"):
          status, out = remote.execute(user("carol", "timeout 30 ${foreground} --listen tcp:127.0.0.1:19177 2>&1"))
          # 124 is the timeout's: still running.
          assert status not in (0, 124) and "tcp:127.0.0.1:19177" in out, (status, out)
          no_tcp_listener()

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
