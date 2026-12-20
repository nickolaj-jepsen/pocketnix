# nixosModules.remote for a home-manager user: the same units and config, in
# that user's home. Lingering is the system's to enable; docs/getting-started.md
# says so.
{self}: {
  config,
  lib,
  pkgs,
  ...
}: let
  cfg = config.pocketnix.remote;
  shared = import ./gui-units.nix {inherit lib pkgs;};
  inherit (shared) remote;

  # Not in a `pocketnix/` directory: finding one in the config home and no state
  # directory, systemd takes it for the state directory of an older systemd.
  agentConfigPath = "pocketnix-agent.json";
  units = shared.remoteUnits {
    inherit (cfg) package;
    compositor = cfg.gui.package;
    configPath = "${config.xdg.configHome}/${agentConfigPath}";
  };
  systemctl = config.systemd.user.systemctlPath;

  # A unit of NixOS's shape in home-manager's. It names what the shared units use,
  # so a new attribute fails here instead of going missing. `enableDefaultPath`
  # has no effect: home-manager gives a unit no default PATH to turn off.
  toHm = {
    description,
    wantedBy ? [],
    requires ? [],
    after ? [],
    bindsTo ? [],
    partOf ? [],
    unitConfig ? {},
    restartIfChanged ? true,
    enableDefaultPath ? true,
    path ? [],
    environment ? {},
    serviceConfig ? null,
    socketConfig ? null,
  }:
    assert builtins.isBool enableDefaultPath;
      {
        Unit =
          unitConfig
          // {
            Description = description;
            Requires = requires;
            After = after;
            BindsTo = bindsTo;
            PartOf = partOf;
          }
          // lib.optionalAttrs (!restartIfChanged) {X-SwitchMethod = "keep-old";};
        Install.WantedBy = wantedBy;
      }
      // lib.optionalAttrs (serviceConfig != null) {
        Service =
          serviceConfig
          // {
            Environment = lib.mapAttrsToList (k: v: builtins.toJSON "${k}=${v}") (environment // lib.optionalAttrs (path != []) {PATH = lib.makeBinPath path;});
          };
      }
      // lib.optionalAttrs (socketConfig != null) {Socket = socketConfig;};
in {
  imports = [(import ./remote-options.nix {inherit self;})];

  config = lib.mkIf cfg.enable (lib.mkMerge [
    {
      assertions = [
        {
          assertion = config.home.username != "root";
          message = "pocketnix.remote: the remote agent never runs as root";
        }
      ];
      xdg.configFile.${agentConfigPath}.source = (pkgs.formats.json {}).generate "pocketnix-agent.json" (shared.remoteAgentConfig {
        gui = cfg.gui.enable;
        inherit (cfg) settings;
        inherit (cfg.terminal) detachedTimeout;
      });
      home.packages = [units.guestTools];
      # After a prompt framework's own init: home-manager's modules for those put theirs past `mkAfter`. They take effect where the user has enabled the shell's own module.
      programs = lib.mkIf cfg.terminal.shellIntegration (let
        hook = shell: lib.mkOrder 5000 "source ${cfg.package}/share/pocketnix/shell-integration/pocketnix.${shell}";
      in {
        bash.initExtra = hook "bash";
        zsh.initContent = hook "zsh";
        fish.interactiveShellInit = hook "fish";
      });
      # For the user's own shells: WAYLAND_DISPLAY stays their desktop's.
      home.sessionVariables.POCKETNIX_GUEST_SOCKET = "\${XDG_RUNTIME_DIR}/${remote.guestSocket}";

      systemd.user.services.pocketnix-agent = toHm units.agent;
      # A lingering manager comes up beside a boot's activation, may have looked for
      # units before they were linked, and reloadSystemd skips one that's still
      # starting. With no manager at all, one starting later finds them itself.
      home.activation.pocketnixRemote = lib.hm.dag.entryAfter ["reloadSystemd"] ''
        (
          export XDG_RUNTIME_DIR="''${XDG_RUNTIME_DIR:-/run/user/$(id -u)}"
          for _ in {1..30}; do
            [[ $(${systemctl} is-active "user@$(id -u).service" 2>/dev/null || true) == activating ]] || break
            sleep 1
          done
          if [[ -z ''${DRY_RUN:-} ]] && ${systemctl} --user daemon-reload 2>/dev/null; then
            ${units.agentActivation systemctl}
            ${lib.optionalString cfg.gui.enable (units.gui.activation systemctl)}
          fi
        )
      '';
    }

    (lib.mkIf cfg.gui.enable {
      systemd.user.sockets = lib.mapAttrs (_: toHm) units.gui.sockets;
      systemd.user.services = lib.mapAttrs (_: toHm) units.gui.services;
    })
  ]);
}
