# homeManagerModules.remote, reached from a client node as the app reaches it:
# one user through home-manager's NixOS module, and one activating it as
# `home-manager switch` does, beside a manager already running.
{
  pkgs,
  self,
  home-manager,
}: let
  inherit (pkgs) lib;
  t = import ./remote-test-lib.nix {inherit pkgs self;};
  inherit (t) cli remote;
  users = {
    # home-manager's NixOS module's.
    alice = 1000;
    # Has a manager of its own, but no agent, and must reach none.
    bob = 1001;
    # Activates by hand.
    carol = 1002;
  };
  rt = name: "/run/user/${toString users.${name}}";
  stateVersion = "26.05";

  # What a standalone `home-manager switch` would activate.
  standalone = extra:
    (home-manager.lib.homeManagerConfiguration {
      inherit pkgs;
      modules = [
        self.homeManagerModules.remote
        {
          home = {
            username = "carol";
            homeDirectory = "/home/carol";
            inherit stateVersion;
          };
          pocketnix.remote.enable = true;
        }
        extra
      ];
    }).activationPackage;
  firstGeneration = standalone {};
  # A new unit text, which mustn't restart the agent, and a new config, which must reach it.
  secondGeneration = standalone {
    pocketnix.remote.package = pkgs.symlinkJoin {
      name = "pocketnix-remote-again";
      paths = [self.packages.${pkgs.stdenv.hostPlatform.system}.pocketnix-remote];
    };
    pocketnix.remote.settings.terminal = {
      profiles = [{name = "second-generation";}];
      defaultProfile = "second-generation";
    };
  };
in
  pkgs.testers.runNixOSTest {
    name = "pocketnix-remote-hm";
    defaults = ./test-node.nix;

    nodes.remote = {
      imports = [home-manager.nixosModules.home-manager];
      home-manager.users.alice = {
        imports = [self.homeManagerModules.remote];
        home = {
          inherit stateVersion;
          # On home-manager's profile, so that the compositor's own PATH must find it.
          packages = [pkgs.foot];
        };
        pocketnix.remote.enable = true;
        # They're what read home.sessionVariables.
        programs.bash.enable = true;
        programs.zsh.enable = true;
        programs.fish = {
          enable = true;
          generateCompletions = false;
        };
      };
      specialisation.starship.configuration.home-manager.users.alice.programs.starship.enable = true;
      specialisation.hooks-off.configuration.home-manager.users.alice.pocketnix.remote.terminal.shellIntegration = false;
      # What a first boot may do: alice's manager looks for units before they're
      # linked, and is still starting when home-manager's reloadSystemd asks.
      systemd.services.home-manager-alice.serviceConfig.ExecStartPre = "${pkgs.coreutils}/bin/sleep 3";
      systemd.user.services.slow-startup = {
        wantedBy = ["default.target"];
        before = ["default.target"];
        unitConfig.ConditionUser = "alice";
        serviceConfig.Type = "oneshot";
        script = ''
          until [ -e "$HOME/.config/systemd/user/pocketnix-agent.service" ]; do sleep 0.2; done
          sleep 3
        '';
      };
      services.openssh = {
        enable = true;
        settings = {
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
      environment.systemPackages = [cli pkgs.iproute2];
      virtualisation.additionalPaths = [firstGeneration secondGeneration];
      # Nothing to download from, and Nix would keep trying.
      nix.settings.substituters = lib.mkForce [];
      # foot needs one.
      fonts.packages = [pkgs.dejavu_fonts];
      virtualisation.memorySize = 2048;
    };

    nodes.client = {
      environment.systemPackages = [cli pkgs.openssh];
    };

    testScript = {nodes, ...}: ''
      IP = "${nodes.remote.networking.primaryIPAddress}"
      UIDS = ${builtins.toJSON users}
      ${t.pythonHelpers}


      def activate(generation):
          env = {"HOME": "/home/carol", "USER": "carol"}
          remote.succeed(user("carol", f"{generation}/activate --driver-version 1", **env))


      SSH = "ssh -n -i /tmp/key -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null"
      AGENT = "${rt "alice"}/${remote.agentSocket}"

      start_all()
      remote.wait_for_unit("sshd.service")
      # Until then the agent's unit may not exist yet, which wait_for_unit fails on.
      remote.wait_for_unit("home-manager-alice.service")
      manager_up("alice")
      remote.wait_for_unit("pocketnix-agent.service", "alice")
      remote.wait_for_file(AGENT)
      client.wait_for_unit("multi-user.target")
      client.succeed("install -m 600 ${t.snakeOilPrivateKey} /tmp/key")

      with subtest("the module's config keeps the machine out of the phone's hands"):
          kept_off(json.loads(remote.succeed("cat /home/alice/.config/pocketnix-agent.json")))

      with subtest("the agent's state stays out of the config home"):
          remote.succeed("test -d /home/alice/.local/state/pocketnix && ! test -L /home/alice/.local/state/pocketnix")

      with subtest("a user without the module has no agent"):
          manager_up("bob")
          remote.wait_for_unit("default.target", "bob")
          remote.fail(user("bob", "systemctl --user cat pocketnix-agent.service"))

      with subtest("the agent is reached through sshd's streamlocal forwarding"):
          tunnel("alice", "/tmp/a.sock")
          print("features:", control("/tmp/a.sock")["hello"]["features"])

      with subtest("a pty runs as the user and echoes"):
          out = exec_tab("/tmp/a.sock", "id -un; echo pty-$((6*7))")
          assert "alice" in out and "pty-42" in out, out

      with subtest("a tab has the compositor's display, the agent's socket, and pocketnix-guest"):
          out = exec_tab("/tmp/a.sock", 'printf "wayland:%s guest:%s\n" "$WAYLAND_DISPLAY" "$POCKETNIX_GUEST_SOCKET"; pocketnix-guest host')
          assert "wayland:${remote.waylandDisplay} guest:${rt "alice"}/${remote.guestSocket}" in out, out
          assert '"connected"' in out, out

      ${builtins.readFile ./shell-hooks-test.py}


      def run_shell(command, text):
          return client.succeed(f"${cli}/bin/pocketnix agent --connect unix:/tmp/a.sock exec --command {shlex.quote(command)} --input $'{text}'")


      def switch_to(specialisation):
          toplevel = "${nodes.remote.system.build.toplevel}"
          remote.succeed(f"{toplevel}/specialisation/{specialisation}/bin/switch-to-configuration test" if specialisation else f"{toplevel}/bin/switch-to-configuration test")
          remote.wait_for_unit("home-manager-alice.service")
          remote.wait_for_unit("pocketnix-agent.service", "alice")


      SHELLS = ["bash", "zsh", "fish"]

      with subtest("an interactive bash, zsh and fish report the directory and mark prompts and output"):
          for shell in SHELLS:
              out = shell_bytes(run_shell, shell)
              assert reports(out), (shell, out)

      with subtest("with the hooks off, bash and zsh print no OSC 7 or 133"):
          switch_to("hooks-off")
          for shell in ["bash", "zsh"]:
              out = shell_bytes(run_shell, shell)
              assert silent(out), (shell, out)

      with subtest("a prompt framework keeps its prompt and the hooks still report"):
          switch_to("starship")
          for shell in SHELLS:
              out = shell_bytes(run_shell, shell)
              assert reports(out), (shell, out)
              assert STARSHIP_PROMPT in out, (shell, out)
          switch_to(None)

      with subtest("the user's own login shells find the agent's socket, and keep their own display"):
          for shell in ("bash", "zsh", "fish"):
              probe = shlex.quote('echo "guest:$POCKETNIX_GUEST_SOCKET wayland:$WAYLAND_DISPLAY"')
              session = client.succeed(f"{SSH} alice@{IP} {shell} -lc {shlex.quote(probe)}")
              assert session.strip().endswith("guest:${rt "alice"}/${remote.guestSocket} wayland:"), (shell, session)

      with subtest("reclaim, power and update requests are refused as disabled"):
          refuses_disabled("/tmp/a.sock")

      with subtest("the gui stream shows a remote's foot in zstd, and lists the profile's apps"):
          out = shows_foot("alice", "/tmp/a.sock", "/home/alice/.nix-profile/bin/foot")
          assert any("foot" in app for app in out["apps"]), out

      with subtest("a second local user can't connect"):
          refused_second_user("alice")

      with subtest("the agent listens on no TCP address"):
          execstart = remote.succeed(user("alice", "systemctl --user show -P ExecStart pocketnix-agent.service"))
          assert "unix:" in execstart and "tcp:" not in execstart, execstart
          no_tcp_listener()

      with subtest("a switch with the manager running starts the services"):
          manager_up("carol")
          remote.wait_for_unit("default.target", "carol")
          remote.fail("test -e ${rt "carol"}/${remote.agentSocket}")
          activate("${firstGeneration}")
          remote.wait_for_unit("pocketnix-agent.service", "carol")
          remote.wait_for_unit("pocketnix-wayland.socket", "carol")
          remote.wait_for_file("${rt "carol"}/${remote.agentSocket}")
          tunnel("carol", "/tmp/c.sock")
          out = exec_tab("/tmp/c.sock", "id -un; echo pty-$((6*7))")
          assert "carol" in out and "pty-42" in out, out
          refuses_disabled("/tmp/c.sock")

      with subtest("a later switch keeps the running agent, and reloads its config"):
          pid = remote.succeed(user("carol", "systemctl --user show -P MainPID pocketnix-agent.service")).strip()
          activate("${secondGeneration}")
          after = remote.succeed(user("carol", "systemctl --user show -P MainPID pocketnix-agent.service")).strip()
          assert pid == after, (pid, after)
          def reloaded(_):
              profiles = control("/tmp/c.sock")["snapshots"][W["TypeConfig"]]["terminal"]["profiles"]
              return any(p["name"] == "second-generation" for p in profiles)
          retry(reloaded, timeout_seconds=30)

      with subtest("without lingering, the services last only as long as a login"):
          client.succeed("systemctl stop tunnel-alice")
          remote.succeed("loginctl disable-linger alice")
          remote.wait_until_fails(f"test -S {AGENT}", timeout=60)
          # sshd's login brings the user's manager up, and the first channels may beat the agent.
          tunnel("alice", "/tmp/login.sock")
          client.wait_until_succeeds("${cli}/bin/pocketnix agent --connect unix:/tmp/login.sock ping", timeout=60)
          client.succeed("systemctl stop tunnel-alice")
          remote.wait_until_fails(f"test -S {AGENT}", timeout=60)
    '';
  }
