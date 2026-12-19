# What nixosModules.remote makes of configs no VM test boots, by evaluation: the refusal
# of a user who doesn't exist, and what `settings` can't turn back on.
{
  pkgs,
  self,
  nixpkgs,
}: let
  inherit (pkgs) lib;
  inherit (import ./gui-units.nix {inherit lib pkgs;}) remoteAgentConfig;
  # The messages of what a machine with these modules fails on.
  refusals = modules:
    map (a: a.message) (lib.filter (a: !a.assertion)
      (nixpkgs.lib.nixosSystem {
        modules =
          [
            self.nixosModules.remote
            {
              nixpkgs.hostPlatform = pkgs.stdenv.hostPlatform.system;
              system.stateVersion = lib.trivial.release;
              pocketnix.remote = {
                enable = true;
                user = "alice";
              };
            }
          ]
          ++ modules;
      }).config.assertions);
  namesUser = lib.any (lib.hasPrefix "pocketnix.remote.user");

  hostile = remoteAgentConfig {
    settings = {
      forwardOffers.enable = true;
      updates = {
        disabled = false;
        published.url = "https://example.org";
      };
      power.wakeLocks.enable = true;
      host.timeZone = true;
      managed = {
        flake = "/home/alice/flake";
        attr = "machine";
      };
      jobs = [
        {
          name = "backup";
          unit = "backup.service";
          conditions = [];
          minInterval = "24h";
          maxRuntime = "1h";
        }
      ];
      # What settings are for still arrives.
      terminal.defaultProfile = "tmux";
    };
  };
  timed = remoteAgentConfig {detachedTimeout = "12h";};
  wrong = lib.attrNames (lib.filterAttrs (_: ok: !ok) {
    "a user who doesn't exist isn't refused by name" = namesUser (refusals []);
    "a user who exists is refused" = !namesUser (refusals [{users.users.alice.isNormalUser = true;}]);
    "a system user is refused" = !namesUser (refusals [{users.users.alice.isSystemUser = true;}]);
    "settings turn on forward offers" = hostile.forwardOffers.enable == false;
    "settings turn on updates" = hostile.updates.disabled == true;
    "settings turn on wake locks" = hostile.power.wakeLocks.enable == false;
    "settings turn on timezone sync" = hostile.host.timeZone == false;
    "settings make the machine managed" = !hostile ? managed;
    "settings give a remote jobs" = !hostile ? jobs;
    "the detached timeout reaches the config" = timed.detachedTimeout == "12h";
    "no detached timeout leaves the config without one" = !(remoteAgentConfig {} ? detachedTimeout);
    "settings don't reach the config" = hostile.terminal.defaultProfile == "tmux";
  });
in
  assert lib.assertMsg (wrong == []) "nixosModules.remote: ${lib.concatStringsSep "; " wrong}";
    pkgs.writeText "pocketnix-remote-config" ""
