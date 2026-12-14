# The options nixosModules.remote and homeManagerModules.remote have in common.
{self}: {
  lib,
  pkgs,
  ...
}: let
  inherit (lib) mkOption mkEnableOption types;
  own = self.packages.${pkgs.stdenv.hostPlatform.system} or {};
  buildsHere = pkgs.stdenv.buildPlatform == pkgs.stdenv.hostPlatform;
  inherit (import ./gui-units.nix {inherit lib pkgs;}) goDuration;
in {
  options.pocketnix.remote = {
    enable = mkEnableOption "the agent for the pocketnix app to reach over ssh";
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
    terminal.detachedTimeout = mkOption {
      type = types.nullOr (types.strMatching goDuration);
      default = null;
      example = "12h";
      description = ''
        How long a terminal session may stay detached (a Go duration such as
        `12h`), counted from the moment the app's stream to it ended. The agent
        then ends it as closing its tab does, and drops a session whose program
        has exited and that the app never reattached. Null or a zero duration (`0`,
        `0s`) keeps both until the tab is closed in the app, so a remote collects sessions until then.
      '';
    };
    settings = mkOption {
      type = types.attrsOf (pkgs.formats.json {}).type;
      default = {};
      example = {
        terminal = {
          profiles = [
            {
              name = "tmux";
              command = "tmux new-session -A -s main";
            }
          ];
          defaultProfile = "tmux";
        };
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
        turn back on what a remote keeps off: updates, managed rebuilds, reclaim,
        timezone sync, wake locks and forward offers.
      '';
    };
  };
}
