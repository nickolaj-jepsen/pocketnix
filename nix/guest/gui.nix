# Guest GUI backends (Wayland compositor, video bridge, touch helper), audio and GPU support.
{
  config,
  lib,
  pkgs,
  ...
}: let
  cfg = config.pocketnix.guest;
  inherit (lib) mkIf mkDefault mkMerge;

  wire = import ../wire.nix;
  sockets = wire.values wire.paths.sockets;
  audio = wire.values wire.agent.audio;
  shared = import ../gui-units.nix {inherit lib pkgs;};
  guestSocket = sockets.GuestSocket;
  audioPipe = "/run/pocketnix-audio";
  inherit (cfg) gui;
  theme = cfg.terminal.theme;
  waylandDisplay = sockets.WAYLAND_DISPLAY;
  waylandBackend = gui.enable && lib.elem "wayland" gui.backends;
  videoBackend = gui.enable && lib.elem "video" gui.backends;
  touchSocket = "/run/pocketnix-touch.sock";
  guestExe = lib.getExe' cfg.package "pocketnix-guest";

  guiUnits = shared.guiUnits {
    compositor = gui.package;
    inherit guestExe guestSocket waylandDisplay;
    videoEncoder =
      if gui.perWindowVideo
      then lib.getExe' gui.video.package "pocketnix-video-encoder"
      else null;
  };

  videoUnits = shared.videoUnits {
    bridge = gui.video.package;
    inherit (gui.video) swayConfig;
    inherit (pkgs) sway;
    inherit guestExe touchSocket;
    systemd = config.systemd.package;
    # Input and capture are the session user's alone, and so is its manager's copy of these.
    unitConfig.ConditionUser = cfg.user;
  };

in {
  config = mkIf cfg.enable (mkMerge [
    (mkIf waylandBackend {
      systemd.user.sockets = guiUnits.sockets;
      systemd.user.services = {inherit (guiUnits.services) pocketnix-compositor pocketnix-clipboard;};
      # Every boot and switch runs this in each user's manager.
      system.userActivationScripts.pocketnix-gui = {
        deps = ["pocketnix-env"];
        text = guiUnits.activation "${config.systemd.package}/bin/systemctl";
      };
    })

    (mkIf videoBackend {
      # The touch helper alone opens /dev/uinput, by a group no user is in: whoever can open it can
      # make any input device. It takes contacts from the session user's bridge, and nothing else.
      # Not `uinput`: a process keeps its supplementary groups across a switch, so a group any user
      # ever held can't guard the node.
      boot.kernelModules = ["uinput"];
      # Not named as the service: its dynamic user would then collide with the group.
      users.groups.pocketnix-uinput = {};
      services.udev.packages = [
        (pkgs.writeTextDir "etc/udev/rules.d/60-pocketnix-touch.rules" ''
          SUBSYSTEM=="misc", KERNEL=="uinput", GROUP="pocketnix-uinput", MODE="0660", OPTIONS+="static_node=uinput"
        '')
      ];
      systemd.sockets.pocketnix-touch = {
        description = "pocketnix touch helper socket";
        wantedBy = ["sockets.target"];
        listenStreams = [touchSocket];
        # The helper also checks the peer's uid.
        socketConfig = {
          SocketUser = cfg.user;
          SocketMode = "0600";
        };
      };
      systemd.services.pocketnix-touch = {
        description = "pocketnix touch helper: the video desktop's touchscreen";
        requires = ["pocketnix-touch.socket"];
        after = ["pocketnix-touch.socket"];
        # A restart remakes the device, which ends a running desktop's touch.
        restartIfChanged = false;
        serviceConfig = {
          # As the udev rule leaves the node, which a switch doesn't apply to one that exists
          # already (the AVF kernel has uinput built in).
          ExecStartPre = [
            "+${pkgs.coreutils}/bin/chgrp pocketnix-uinput /dev/uinput"
            "+${pkgs.coreutils}/bin/chmod 0660 /dev/uinput"
          ];
          ExecStart = lib.escapeShellArgs [(lib.getExe' gui.video.package "pocketnix-touch") "--user" cfg.user];
          DynamicUser = true;
          SupplementaryGroups = ["pocketnix-uinput"];
          DevicePolicy = "closed";
          DeviceAllow = ["/dev/uinput rw"];
          CapabilityBoundingSet = "";
          NoNewPrivileges = true;
          PrivateNetwork = true;
          IPAddressDeny = "any";
          RestrictAddressFamilies = "AF_UNIX";
          ProtectSystem = "strict";
          ProtectHome = true;
          ProtectKernelTunables = true;
          ProtectKernelModules = true;
          ProtectKernelLogs = true;
          ProtectControlGroups = true;
          ProtectClock = true;
          ProtectHostname = true;
          ProtectProc = "invisible";
          ProcSubset = "pid";
          RestrictNamespaces = true;
          RestrictRealtime = true;
          LockPersonality = true;
          MemoryDenyWriteExecute = true;
          SystemCallArchitectures = "native";
          SystemCallFilter = ["@system-service" "~@privileged @resources"];
          UMask = "0077";
        };
      };
      # The desktop's libinput backend, as the session user, opens the device's node: no one
      # else may. The user can write there itself: what bounds it is the device's capabilities,
      # touch alone, not the helper's validation. By an ACL, since a group would wait for the
      # user's manager to restart, and udev deprecates OWNER for a user that isn't a system one.
      # Matches the helper's ids (`Device::create`) on a virtual device, so no HID
      # device of that name gets the ACL. `cfg.user` is a safe word (the user assertion).
      services.udev.extraRules = ''
        SUBSYSTEM=="input", KERNEL=="event*", ACTION!="remove", DEVPATH=="/devices/virtual/input/*", ATTRS{name}=="pocketnix touch", ATTRS{id/vendor}=="1209", ATTRS{id/product}=="7070", MODE="0600", RUN+="${pkgs.acl}/bin/setfacl -m u:${cfg.user}:rw $devnode"
      '';
      systemd.user.sockets = videoUnits.sockets;
      systemd.user.services = videoUnits.services;
      system.userActivationScripts.pocketnix-video = {
        deps = ["pocketnix-env"];
        text = videoUnits.activation "${config.systemd.package}/bin/systemctl";
      };
    })

    (mkIf gui.enable {
      services.pipewire = {
        enable = mkDefault true;
        pulse.enable = mkDefault true;
        # PipeWire picks S32LE, which the phone's crosvm (GrapheneOS 17)
        # hands AAudio as 24-bit packed: every sample misaligns into static.
        wireplumber.extraConfig.pocketnix-virtio-snd."monitor.alsa.rules" = [
          {
            matches = [{"alsa.driver_name" = "virtio_snd";}];
            actions.update-props."audio.format" = "S16LE";
          }
        ];
        # Sound for the app's own player (the agent's audio stream); with AVF's
        # sound device, its card outranks this sink.
        extraConfig.pipewire.pocketnix-audio."context.modules" = [
          {
            name = "libpipewire-module-pipe-tunnel";
            args = {
              "tunnel.mode" = "sink";
              "pipe.filename" = audioPipe;
              "audio.format" = audio.AUDIO_FORMAT;
              "audio.rate" = audio.AUDIO_RATE;
              "audio.channels" = audio.AUDIO_CHANNELS;
              "audio.position" = ["FL" "FR"];
              "stream.props" = {
                "node.name" = "pocketnix-android";
                "node.description" = "Android";
                "priority.session" = 100;
              };
            };
          }
        ];
      };
      systemd.tmpfiles.rules = lib.mkIf config.services.pipewire.enable ["p ${audioPipe} 0600 ${cfg.user} - -"];
      # logind gives /dev/snd only to sessions on a seat, and the user manager
      # PipeWire runs in, tabs and the console have none.
      users.users.${cfg.user}.extraGroups = ["audio"];
      security.rtkit.enable = mkDefault true;
      # The location portal pulls in geoclue and ModemManager (~85 MiB), and a
      # VM has no location to give it. Its location test runs without geoclue
      # anyway, and aborts.
      nixpkgs.overlays = [
        (_: prev: {
          xdg-desktop-portal = (prev.xdg-desktop-portal.override {enableGeoLocation = false;}).overrideAttrs {doCheck = false;};
        })
      ];
      xdg.portal = {
        enable = mkDefault true;
        # Its wallpaper portal pulls in gnome-desktop, gtk4 and GStreamer's
        # plugins (~180 MiB) for a wallpaper no window here shows.
        extraPortals = [
          (pkgs.xdg-desktop-portal-gtk.overrideAttrs (o: {
            buildInputs = lib.remove pkgs.gnome-desktop o.buildInputs;
            mesonFlags = (o.mesonFlags or []) ++ ["-Dwallpaper=disabled"];
          }))
        ];
        config.common.default = mkDefault "gtk";
      };
      # GTK's own loaders can't read SVG, so most icons would draw blank.
      programs.gdk-pixbuf.modulePackages = [pkgs.librsvg];
      # GTK's stock icons, image-missing too, come from a theme, which NixOS
      # installs (with its cache) only for a desktop. wl-copy and wl-paste
      # reach the clipboard the bridge shares with Android.
      environment.systemPackages = [pkgs.adwaita-icon-theme pkgs.wl-clipboard];
      gtk.iconCache.enable = mkDefault true;
      # enableDefaultPackages adds CJK, unifont and freefont (~145 MiB) to this.
      fonts.packages = [pkgs.dejavu_fonts pkgs.liberation_ttf pkgs.noto-fonts-color-emoji];
    })

    (mkIf cfg.gpu.enable (let
      kernelPackages = config.boot.kernelPackages;
      # Only the AVF kernel carries the tree to build against.
      relinquish = lib.optional (kernelPackages.kernel ? kernelSource) (kernelPackages.callPackage ../vgpu-relinquish/package.nix {});
    in {
      hardware.graphics.enable = true;
      boot.extraModulePackages = relinquish;
      boot.kernelModules = lib.optional (relinquish != []) "vgpu_relinquish";
    }))
  ]);
}
