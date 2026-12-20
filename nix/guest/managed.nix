# Managed guest (pocketnix.guest.managed): seed flake, rebuild units and Nix settings.
{
  config,
  lib,
  pkgs,
  ...
}: let
  cfg = config.pocketnix.guest;
  inherit (lib) mkIf mkDefault;

  wire = import ../wire.nix;
  mgd = cfg.managed;
  inherit (cfg) gui;
  theme = cfg.terminal.theme;

  # Relative to the user's home. Apps run without being kept live here; it's
  # emptied at boot, before the garbage collection.
  adhocProfile = ".local/state/nix/profiles/pocketnix-adhoc";
  # The flake a managed guest starts from.
  managedSeed = pkgs.runCommand "pocketnix-managed-seed" {} ''
    mkdir $out
    substitute ${../managed/flake.nix} $out/flake.nix --subst-var-by version ${lib.fileContents ../../VERSION}
    cp ${../managed/configuration.nix} $out/configuration.nix
    echo '${builtins.toJSON mgd.selections}' > $out/pocketnix.json
  '';

in {
  config = mkIf (cfg.enable && mgd.enable) (let
      sel = mgd.selections;
      nixpkgs = self.inputs.nixpkgs;
    in {
      networking.hostName = mkDefault "pocketnix";
      pocketnix.guest.user = mkIf (sel.user != "") sel.user;
      users.users = mkIf (sel.user != "") {
        ${sel.user} = {
          isNormalUser = true;
          extraGroups = ["wheel"];
        };
      };
      security.sudo.wheelNeedsPassword = mkDefault false;
      # Rebuilding on the phone costs minutes of evaluation: only when asked.
      pocketnix.guest.updates.checkInterval = mkDefault null;
      # A default, so configuration.nix can override the app.
      pocketnix.guest.updates.keepGenerations = mkDefault sel.keepGenerations;

      nix.settings = {
        experimental-features = ["nix-command" "flakes"];
        extra-substituters = [wire.release.cache.url];
        extra-trusted-public-keys = [wire.release.cache.key];
        # A full-width build in the VM freezes the whole phone.
        max-jobs = mkDefault 1;
        cores = mkDefault 2;
        # A check instantiates the system's derivations again; keeping them for live outputs only costs disk.
        keep-derivations = mkDefault false;
      };
      # Builds run in the daemon; the agent runs evaluation under the same quota.
      nix.daemonCPUSchedPolicy = mkDefault "idle";
      nix.daemonIOSchedClass = mkDefault "idle";
      systemd.services.nix-daemon.serviceConfig.CPUQuota = mgd.cpuQuota;
      # `nixpkgs#…` is the system's own nixpkgs, fetched by rev rather than kept
      # in the closure: what the app's package index lists, and what the cache has.
      nix.registry.nixpkgs.to = {
        type = "github";
        owner = "NixOS";
        repo = "nixpkgs";
        inherit (nixpkgs) rev narHash;
      };
      environment.profiles = mkAfter ["$HOME/${adhocProfile}"];

      services.openssh = mkIf sel.services.ssh {
        enable = true;
        settings.PasswordAuthentication = mkDefault false;
        settings.KbdInteractiveAuthentication = mkDefault false;
      };
      pocketnix.guest.forwards.ssh = mkIf sel.services.ssh {
        guestPort = 22;
        # The app's managed SERVICES and the CLI's sshProxyDefaultPort name this port.
        hostPort = 2022;
      };
      services.tailscale = mkIf sel.services.tailscale {
        enable = true;
        # `tailscale up` from a tab, without sudo.
        extraSetFlags = lib.optional (sel.user != "") "--operator=${sel.user}";
      };
      virtualisation.podman = mkIf sel.services.podman {
        enable = true;
        # Images no container uses come back with a pull; the phone's space doesn't.
        autoPrune = {
          enable = mkDefault true;
          flags = mkDefault ["--all"];
        };
      };
      pocketnix.guest.gui = mkIf sel.services.gui {
        enable = true;
        # Desktop layouts; phone density leaves them a column wide.
        appDefaults.firefox.size = mkDefault "compact";
      };
      # Its sessions outlive the app's tabs, which end with the app's process.
      environment.systemPackages = [pkgs.zellij] ++ lib.optional sel.services.gui pkgs.foot;
      pocketnix.guest.terminal = {
        profiles = {
          shell = {};
          zellij.command = "zellij attach --create main";
        };
        theme.colors = lib.mapAttrs (_: mkDefault) (import ./catppuccin-mocha.nix);
        theme.fontFamily = mkDefault {
          package = pkgs.jetbrains-mono;
          family = "JetBrains Mono";
        };
      };

      systemd.services.pocketnix-managed-seed = {
        description = "Seed the guest's flake";
        wantedBy = ["multi-user.target"];
        before = ["pocketnix-agent.service"];
        unitConfig.ConditionPathExists = "!${mgd.flake}/flake.nix";
        serviceConfig.Type = "oneshot";
        script = ''
          mkdir -p ${lib.escapeShellArg mgd.flake}
          for f in ${managedSeed}/*; do
            install -m 0644 "$f" ${lib.escapeShellArg mgd.flake}/
          done
        '';
      };
    });
}
