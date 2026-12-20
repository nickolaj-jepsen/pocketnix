# AVF platform: Google's guest kernel, repart raw disk image, systemd-boot and first-boot setup.
{self}: {
  config,
  lib,
  pkgs,
  extendModules,
  modulesPath,
  ...
}: let
  cfg = config.pocketnix.guest;
  inherit (lib) mkIf mkDefault;

  wire = import ../wire.nix;
  sockets = wire.values wire.paths.sockets;
  rootLabel = (wire.values wire.image.root).RootLabel;

  # Mirrors systemd-boot-builder.py's copy_from_file naming, so the first
  # `switch` adopts generation 1's files instead of leaving strays behind.
  efiName = path: builtins.unsafeDiscardStringContext "/EFI/nixos/${baseNameOf (dirOf path)}-${baseNameOf path}.efi";

  # extendModules keeps nixpkgs' repart module (it sets system.build.image
  # unconditionally) out of the guest's own system.
  image =
    (extendModules {
      modules = [
        (modulesPath + "/image/repart.nix")
        # NixOS 26.11 builds no repart image without its enable, which 26.05 doesn't have.
        # Under `config`: a module whose whole shape reads `options` recurses.
        ({options, ...}: {config = lib.optionalAttrs (options.image.repart ? enable) {image.repart.enable = true;};})
        ({config, ...}: let
          inherit (config.system.build) toplevel;
          kernel = "${config.boot.kernelPackages.kernel}/${config.system.boot.loader.kernelFile}";
          initrd = "${config.system.build.initialRamdisk}/${config.system.boot.loader.initrdFile}";
          efiArch = pkgs.stdenv.hostPlatform.efiArch;
          systemdBoot = "${pkgs.systemd}/lib/systemd/boot/efi/systemd-boot${efiArch}.efi";
        in {
          image.repart = {
            name = "${config.networking.hostName}-pocketnix";
            sectorSize = 512;
            partitions = {
              "10-esp" = {
                contents = {
                  # u-boot runs the removable path; bootctl (every switch) wants the EFI/systemd copy.
                  "/EFI/BOOT/BOOT${lib.toUpper efiArch}.EFI".source = systemdBoot;
                  "/EFI/systemd/systemd-boot${efiArch}.efi".source = systemdBoot;
                  ${efiName kernel}.source = kernel;
                  ${efiName initrd}.source = initrd;
                  "/loader/loader.conf".source = pkgs.writeText "loader.conf" ''
                    timeout ${toString config.boot.loader.timeout}
                    default nixos-generation-1.conf
                  '';
                  "/loader/entries/nixos-generation-1.conf".source = pkgs.writeText "nixos-generation-1.conf" ''
                    title NixOS
                    version Generation 1
                    linux ${efiName kernel}
                    initrd ${efiName initrd}
                    options init=${toplevel}/init ${toString config.boot.kernelParams}
                  '';
                };
                repartConfig = {
                  Type = "esp";
                  Format = "vfat";
                  Label = "ESP";
                  # Room for several generations' kernel + initrd.
                  SizeMinBytes = "512M";
                };
              };
              "20-root" = {
                storePaths = [toplevel];
                contents."/nix-path-registration".source = "${pkgs.closureInfo {rootPaths = [toplevel];}}/registration";
                repartConfig = {
                  Type = "root";
                  Format = "ext4";
                  Label = rootLabel;
                  Minimize = "guess";
                };
              };
            };
          };
        })
      ];
    }).config.system.build.image;

  # The same image assembled by another system's tools: systemd-repart needs
  # `unshare --map-root-user`, which fails under multithreaded qemu-user, so a
  # binfmt host must assemble it natively.
  imageArgs = removeAttrs (lib.functionArgs (import (modulesPath + "/image/repart-image.nix"))) [
    "name"
    "version"
    "baseName"
    "compression"
    "fileSystems"
    "finalPartitions"
    "split"
    "seed"
    "definitionsDirectory"
    "imageSize"
    "sectorSize"
    "mkfsEnv"
    "createEmpty"
  ];
  imageBuiltOn = system:
    if system == pkgs.stdenv.buildPlatform.system
    then image
    else
      (image.override (lib.intersectAttrs imageArgs (import pkgs.path {inherit system;}))).overrideAttrs {
        # The override's stdenv sets --architecture, which picks the root partition's GPT type.
        inherit (image) systemdRepartFlags;
        # Host-tool repart's CopyFiles= follows a store path that is itself a
        # symlink and copies its target.
        postPatch = ''
          chmod u+w $finalRepartDefinitions/
          for conf in $finalRepartDefinitions/*.conf; do
            links=$(sed -n 's|^CopyFiles=\(/nix/store/[^:]*\).*|\1|p' "$conf" | while read -r p; do if [ -L "$p" ]; then echo "$p"; fi; done)
            for p in $links; do
              sed -i "s|^CopyFiles=$p\(:$p\)\?\$|MakeSymlinks=$p:$(readlink "$p")|" "$conf"
            done
          done
        '';
      };

in {
  config = mkIf (cfg.enable && cfg.avf.enable) {
      system.build.pocketnixImage = lib.genAttrs ["aarch64-linux" "x86_64-linux"] imageBuiltOn;

      boot.kernelPackages = mkDefault (pkgs.linuxPackagesFor (pkgs.callPackage ./avf-kernel/package.nix {}));
      boot.kernelParams = [
        "console=hvc0"
        # nix/AGENTS.md's MPAM trap.
        "arm64.nompam"
        # Each guest timer wakes a vCPU thread on the phone: no lockup
        # detectors (an hrtimer per vCPU), and let idle timers batch.
        "nowatchdog"
        "kfence.deferrable=1"
        "rcutree.enable_rcu_lazy=1"
        "workqueue.power_efficient=1"
      ];
      # The defaults name PC storage/USB drivers this kernel doesn't ship; virtio is built in.
      boot.initrd.includeDefaultModules = false;
      # Other modules still ask for drivers (tpm-crb, …) this fixed kernel lacks.
      boot.initrd.allowMissingModules = true;
      boot.initrd.availableKernelModules = ["virtio_pci" "virtio_blk"];
      # Plain ext4 on virtio, and no TPM in the kernel: stage 1 needs neither
      # dbus (which copies in the whole systemd package), lvm2 nor tpm2-tss.
      boot.initrd.systemd.dbus.enable = mkDefault false;
      boot.initrd.systemd.tpm2.enable = mkDefault false;
      systemd.tpm2.enable = mkDefault false;
      services.lvm.enable = mkDefault false;

      boot.loader.systemd-boot.enable = true;
      # u-boot's EFI variables don't persist; systemd-boot lives at the removable path.
      boot.loader.efi.canTouchEfiVariables = false;
      # The app's boot-menu start taps a key on hvc0 to show the menu.
      boot.loader.timeout = mkDefault 0;
      # Google's kernel has no efivarfs but has /sys/firmware/efi: a plain switch's
      # `bootctl status` exits 1, so every switch takes the --no-variables install path.
      system.build.installBootLoader = mkIf cfg.avf.wrapBootLoader (lib.mkForce (pkgs.writeShellScript "install-bootloader-pocketnix" ''
        export NIXOS_INSTALL_BOOTLOADER=1
        exec ${(extendModules {modules = [{pocketnix.guest.avf.wrapBootLoader = false;}];}).config.system.build.installBootLoader} "$@"
      ''));

      fileSystems."/" = {
        device = "/dev/disk/by-label/${rootLabel}";
        fsType = "ext4";
        # The app grows the image file (docs/configuration.md, Storage).
        autoResize = true;
        # Each delete reaches the phone at once, so the storage balloon's cap holds between trims.
        options = ["discard"];
      };
      fileSystems."/boot" = {
        device = "/dev/disk/by-label/ESP";
        fsType = "vfat";
        options = ["umask=0077"];
      };
      boot.growPartition = true;

      # dhcpcd waiting on Google's kernel's dummy, ifb and tunnel devices
      # slowed boot by seconds; only the virtio NIC gets DHCP, with no ARP probe.
      networking.dhcpcd.allowInterfaces = mkDefault ["en*" "eth*"];
      networking.dhcpcd.denyInterfaces = ["dummy*" "ifb*"];
      networking.dhcpcd.extraConfig = "noarp";

      # The closure is pushed over adb, and an update copies what changed:
      # drop what a phone terminal doesn't use. The flake registry alone is a
      # nixpkgs source (~200 MiB) that changes with every nixpkgs bump.
      nixpkgs.flake.setFlakeRegistry = mkDefault false;
      nixpkgs.flake.setNixPath = mkDefault false;
      environment.defaultPackages = mkDefault [];
      documentation.nixos.enable = mkDefault false;
      documentation.doc.enable = mkDefault false;
      documentation.info.enable = mkDefault false;
      # Unless Android is the default opener: the defaults and file types need it.
      xdg.mime.enable = mkDefault cfg.integrations.xdgOpen;

      # Nothing for oomd to act on (no slice is monitored), yet it polls.
      systemd.oomd.enable = mkDefault false;
      # Guest RAM is the phone's: compress before anything gets killed.
      zramSwap = {
        enable = mkDefault true;
        algorithm = mkDefault "zstd";
      };
      # Persistent (a failed boot stays readable) but small, and fewer flash
      # syncs. NixOS 26.11 replaced extraConfig with settings, and refuses any
      # definition of extraConfig, even a default.
      services.journald =
        if options.services.journald ? settings
        then {
          settings.Journal = {
            SystemMaxUse = mkDefault "256M";
            SyncIntervalSec = mkDefault "15m";
          };
        }
        else {
          # A config's own extraConfig replaces these.
          extraConfig = mkDefault ''
            SystemMaxUse=256M
            SyncIntervalSec=15m
          '';
        };
      # coredump's own default is a share of the disk, which is the phone's /data.
      systemd.coredump.settings.Coredump.MaxUse = mkDefault "128M";
      # Generations share most files under new store paths: hard-link them.
      nix.settings.auto-optimise-store = mkDefault true;
      # No display: a login on tty1 is a session nobody sees.
      systemd.services."getty@tty1".enable = false;
      systemd.services."autovt@tty1".enable = false;

      # The app's terminal speaks xterm, not serial-getty's default vt220.
      systemd.services."serial-getty@hvc0".environment.TERM = "xterm-256color";
      # The console is the recovery tab; the phone's lock screen is the gate.
      services.getty.autologinUser = mkDefault cfg.user;

      # The image ships an unregistered store; register it once, like sd-image.
      # Early boot: nix-daemon.socket is part of sockets.target, before basic.target.
      systemd.services.pocketnix-first-boot = {
        wantedBy = ["sysinit.target"];
        before = ["sysinit.target" "shutdown.target" "nix-daemon.socket" "nix-daemon.service"];
        after = ["local-fs.target"];
        conflicts = ["shutdown.target"];
        unitConfig = {
          DefaultDependencies = false;
          ConditionPathExists = "/nix-path-registration";
        };
        restartIfChanged = false;
        serviceConfig = {
          Type = "oneshot";
          RemainAfterExit = true;
        };
        script = ''
          ${lib.getExe' config.nix.package.out "nix-store"} --load-db < /nix-path-registration
          touch /etc/NIXOS
          ${lib.getExe' config.nix.package.out "nix-env"} -p /nix/var/nix/profiles/system --set /run/current-system
          rm -f /nix-path-registration
        '';
      };
    };
}
