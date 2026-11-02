# A machine the app reaches over ssh: the agent and the compositor as one
# lingering user's systemd user services, never root, and with everything that
# would let the phone rebuild, power off or re-time the machine turned off
# (`remoteAgentConfig`). The agent listens on a unix socket in a 0700 directory
# of the user's runtime directory; `ssh` is what reaches it.
{self}: {
  config,
  lib,
  pkgs,
  ...
}: let
  cfg = config.pocketnix.remote;
  inherit (lib) mkOption mkEnableOption mkIf mkDefault types;
  shared = import ./gui-units.nix {inherit lib pkgs;};
  inherit (shared) remote;
  own = self.packages.${pkgs.stdenv.hostPlatform.system} or {};
  buildsHere = pkgs.stdenv.buildPlatform == pkgs.stdenv.hostPlatform;

  agentConfigFile = (pkgs.formats.json {}).generate "pocketnix-agent.json" (shared.remoteAgentConfig {
    hostname = config.networking.hostName;
    gui = cfg.gui.enable;
    inherit (cfg) settings;
  });
  agentConfigPath = "pocketnix/agent.json";
  guestExe = lib.getExe' cfg.package "pocketnix-guest";
  # Every user's manager reads these units: only this user's starts them.
  unitConfig.ConditionUser = cfg.user;
  guiUnits = shared.guiUnits {
    compositor = cfg.gui.package;
    inherit guestExe unitConfig;
    guestSocket = "%t/${remote.guestSocket}";
    inherit (remote) waylandDisplay;
    environment.POCKETNIX_GUEST_SOCKET = "%t/${remote.guestSocket}";
  };
  systemctl = "${config.systemd.package}/bin/systemctl";
  # What sshd takes as no local forwarding.
  forwardingOff = v: lib.elem v [false "no" "remote"];
in {
  options.pocketnix.remote = {
    enable = mkEnableOption "the agent for the pocketnix app to reach over ssh";
    user = mkOption {
      type = types.str;
      example = "alice";
      description = ''
        The user the agent and compositor run as, and the app's tabs and windows
        with them. Whoever holds an ssh key that may forward to their socket has
        this user's shell. It lingers, so the services run without a login.
      '';
    };
    package = mkOption {
      type = types.package;
      default =
        if buildsHere && own ? pocketnix-remote
        then own.pocketnix-remote
        else
          pkgs.callPackage ./go.nix {
            pname = "pocketnix-remote";
            tags = ["remote"];
          };
      defaultText = lib.literalExpression "pocketnix.packages.\${system}.pocketnix-remote";
      description = "The pocketnix package providing `pocketnix-agent` and `pocketnix-guest`.";
    };
    gui = {
      enable = mkOption {
        type = types.bool;
        default = true;
        description = ''
          Show this machine's Wayland apps on the phone, through the compositor.
          It runs beside any desktop of the machine's own, with a Wayland display
          of its own: only the app's tabs and the apps it launches get that display.
        '';
      };
      package = mkOption {
        type = types.package;
        default =
          if buildsHere && own ? pocketnix-compositor
          then own.pocketnix-compositor
          else pkgs.callPackage ./compositor.nix {};
        defaultText = lib.literalExpression "pocketnix.packages.\${system}.pocketnix-compositor";
        description = "The package providing `pocketnix-compositor`.";
      };
    };
    settings = mkOption {
      type = types.attrsOf (pkgs.formats.json {}).type;
      default = {};
      example = {
        terminal.profiles = [
          {
            name = "tmux";
            command = "tmux new-session -A -s main";
          }
        ];
        forwards = [
          {
            name = "dev";
            guestPort = 8000;
          }
        ];
      };
      description = ''
        More of the agent's config file (`File` in `go/internal/agent/config.go`):
        terminal profiles, forwards, the share directory and so on. They can't
        turn back on what a remote keeps off: updates, reclaim, timezone sync,
        wake locks and forward offers.
      '';
    };
  };

  config = mkIf cfg.enable (lib.mkMerge [
    {
      assertions = [
        {
          assertion = cfg.user != "root";
          message = "pocketnix.remote.user: the remote agent never runs as root";
        }
        {
          assertion = config.users.users ? ${cfg.user};
          message = "pocketnix.remote.user `${cfg.user}` is not in users.users";
        }
        {
          # sshd checks these first, and then refuses streamlocal whatever AllowStreamLocalForwarding says.
          assertion =
            config.services.openssh.enable
            -> !(forwardingOff (config.services.openssh.settings.AllowTcpForwarding or null)
              || forwardingOff (config.services.openssh.settings.AllowStreamLocalForwarding or null)
              || lib.elem (config.services.openssh.settings.DisableForwarding or null) [true "yes"]);
          message = "pocketnix.remote: the app reaches the agent through sshd's local streamlocal forwarding: AllowTcpForwarding and AllowStreamLocalForwarding must allow `local`, and DisableForwarding must stay off";
        }
      ];
      users.users.${cfg.user}.linger = mkDefault true;
      environment.etc.${agentConfigPath}.source = agentConfigFile;
      # Only the guest command: no xdg-open, since the machine's apps open on the machine.
      environment.systemPackages = [
        (pkgs.runCommand "pocketnix-guest-tools" {} ''
          mkdir -p $out/bin
          ln -s ${guestExe} $out/bin/pocketnix-guest
        '')
      ];
      # For the user's own shells: WAYLAND_DISPLAY stays their desktop's.
      environment.extraInit = ''
        if [ "''${USER:-}" = ${lib.escapeShellArg cfg.user} ] && [ -n "''${XDG_RUNTIME_DIR:-}" ]; then
          export POCKETNIX_GUEST_SOCKET="$XDG_RUNTIME_DIR/${remote.guestSocket}"
        fi
      '';

      systemd.user.services.pocketnix-agent = {
        description = "pocketnix agent";
        wantedBy = ["default.target"];
        inherit unitConfig;
        # Terminal tabs run under the agent, and a switch may be run from one.
        restartIfChanged = false;
        # What the agent passes on to tabs (sessionEnv in go/internal/agent).
        environment = {
          POCKETNIX_GUEST_SOCKET = "%t/${remote.guestSocket}";
          WAYLAND_DISPLAY = remote.waylandDisplay;
        };
        serviceConfig = {
          ExecStart = lib.escapeShellArgs [
            (lib.getExe' cfg.package "pocketnix-agent")
            "--config"
            "/etc/${agentConfigPath}"
            "--listen"
            "unix:%t/${remote.agentSocket}"
            "--guest-socket"
            "%t/${remote.guestSocket}"
            "--state-dir"
            "%S/pocketnix"
            "--no-power"
          ];
          RuntimeDirectory = remote.dir;
          RuntimeDirectoryMode = "0700";
          StateDirectory = "pocketnix";
          StateDirectoryMode = "0700";
          ExecReload = "${pkgs.coreutils}/bin/kill -HUP $MAINPID";
          Restart = "always";
          RestartSec = 1;
        };
      };
      # A switch turning this on finds the user manager running; one changing the
      # config reloads it live. ConditionUser leaves other users' managers out.
      system.userActivationScripts.pocketnix-remote = ''
        ${systemctl} --user start --no-block pocketnix-agent.service
        ${systemctl} --user reload --no-block pocketnix-agent.service || true
      '';
    }

    (mkIf cfg.gui.enable {
      systemd.user.sockets = guiUnits.sockets;
      systemd.user.services = {inherit (guiUnits.services) pocketnix-compositor pocketnix-clipboard;};
      system.userActivationScripts.pocketnix-gui = guiUnits.activation systemctl;
    })
  ]);
}
