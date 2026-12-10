# The desktop VM that video.sh's emulator reaches: the example guest with both GUI backends and
# per-window video, its agent and sshd forwarded to the host's loopback, and clients to test with.
# sshd takes the keys in $SHARED_DIR/authorized_keys, written by video.sh for each run.
{
  repo,
  agentPort,
  sshPort,
}: let
  self = builtins.getFlake "git+file://${repo}";
  inherit (self.inputs) nixpkgs;
  system = "x86_64-linux";
  # The guest's own port; the host's is agentPort.
  guestAgentPort = 9100;
  pkgs = nixpkgs.legacyPackages.${system};
  sys = nixpkgs.lib.nixosSystem {
    inherit system;
    modules = [
      self.nixosModules.default
      "${repo}/example/configuration.nix"
      "${nixpkgs}/nixos/modules/virtualisation/qemu-vm.nix"
      ({config, ...}: {
        documentation.nixos.enable = false;
        pocketnix.guest = {
          avf.enable = false;
          # Reached only through the host's loopback forward below.
          agent.listen = ["tcp:0.0.0.0:${toString guestAgentPort}"];
          gui = {
            enable = true;
            backends = ["wayland" "video"];
            perWindowVideo = true;
          };
        };
        # The store is the host's, seen through an overlay, and the guest's Nix database
        # registers only the system's closure: the collection in the agent's prune after boot
        # leaves a held run's guest without /run/current-system/sw. Null skips it.
        pocketnix.guest.updates.keepGenerations = null;
        networking.firewall.enable = false;
        services.openssh = {
          authorizedKeysFiles = ["/tmp/shared/authorized_keys"];
          # The share shows the host user's uid on every file.
          settings.StrictModes = false;
        };
        # pocketnix-gui-bench is beside the compositor.
        environment.systemPackages = [pkgs.wev pkgs.procps config.pocketnix.guest.gui.package];
        virtualisation = {
          memorySize = 3072;
          diskSize = 4096;
          cores = 4;
          graphics = false;
          # The agent port hands a shell to whoever reaches it, so the guest gets no outbound network.
          restrictNetwork = true;
          forwardPorts = [
            {
              from = "host";
              host.address = "127.0.0.1";
              host.port = agentPort;
              guest.port = guestAgentPort;
            }
            {
              from = "host";
              host.address = "127.0.0.1";
              host.port = sshPort;
              guest.port = 22;
            }
          ];
        };
      })
    ];
  };
in [
  sys.config.system.build.vm
  pkgs.openssh
  pkgs.jq
  (pkgs.writeText "pocketnix-harness-user" sys.config.pocketnix.guest.user)
]
