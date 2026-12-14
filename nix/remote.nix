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
  inherit (lib) mkOption mkIf mkDefault types;
  shared = import ./gui-units.nix {inherit lib pkgs;};
  inherit (shared) remote;

  agentConfigFile = (pkgs.formats.json {}).generate "pocketnix-agent.json" (shared.remoteAgentConfig {
    hostname = config.networking.hostName;
    gui = cfg.gui.enable;
    inherit (cfg) settings;
    inherit (cfg.terminal) detachedTimeout;
  });
  agentConfigPath = "pocketnix/agent.json";
  units = shared.remoteUnits {
    inherit (cfg) package;
    compositor = cfg.gui.package;
    configPath = "/etc/${agentConfigPath}";
    # Every user's manager reads these units: only this user's starts them.
    unitConfig.ConditionUser = cfg.user;
  };
  systemctl = "${config.systemd.package}/bin/systemctl";
  # What sshd takes as no local forwarding.
  forwardingOff = v: lib.elem v [false "no" "remote"];
in {
  imports = [(import ./remote-options.nix {inherit self;})];

  options.pocketnix.remote.user = mkOption {
    type = types.str;
    example = "alice";
    description = ''
      The user the agent and compositor run as, and the app's tabs and windows
      with them. Whoever holds an ssh key that may forward to their socket has
      this user's shell. It lingers, so the services run without a login.
    '';
  };

  config = mkIf cfg.enable (lib.mkMerge [
    {
      assertions = [
        {
          assertion = cfg.user != "root";
          message = "pocketnix.remote.user: the remote agent never runs as root";
        }
        {
          # Not `? ${cfg.user}`: `linger` below defines the attribute for any name.
          assertion = config.users.users.${cfg.user}.isNormalUser || config.users.users.${cfg.user}.isSystemUser;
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
      environment.systemPackages = [units.guestTools];
      # Bash's /etc/bashrc runs promptInit before this; zsh's runs it after, and its hook re-appends its mark each prompt. Set whether or not the shell's own module is enabled: it reads them only when it is.
      programs = lib.mkIf cfg.terminal.shellIntegration (lib.genAttrs ["bash" "zsh" "fish"] (shell: {
        interactiveShellInit = lib.mkAfter "source ${cfg.package}/share/pocketnix/shell-integration/pocketnix.${shell}";
      }));
      # For the user's own shells: WAYLAND_DISPLAY stays their desktop's.
      environment.extraInit = ''
        if [ "''${USER:-}" = ${lib.escapeShellArg cfg.user} ] && [ -n "''${XDG_RUNTIME_DIR:-}" ]; then
          export POCKETNIX_GUEST_SOCKET="$XDG_RUNTIME_DIR/${remote.guestSocket}"
        fi
      '';

      systemd.user.services.pocketnix-agent = units.agent;
      # ConditionUser leaves other users' managers out.
      system.userActivationScripts.pocketnix-remote = units.agentActivation systemctl;
    }

    (mkIf cfg.gui.enable {
      systemd.user.sockets = units.gui.sockets;
      systemd.user.services = {inherit (units.gui.services) pocketnix-compositor pocketnix-clipboard;};
      system.userActivationScripts.pocketnix-gui = units.gui.activation systemctl;
    })
  ]);
}
