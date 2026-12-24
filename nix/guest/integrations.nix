# Guest integrations: cache cleanup, portal, wake locks, notifications, xdg-open and session env.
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
  inherit (cfg) gui;
  waylandDisplay = sockets.WAYLAND_DISPLAY;
  waylandBackend = gui.enable && lib.elem "wayland" gui.backends;
  guestExe = lib.getExe' cfg.package "pocketnix-guest";

  # The session variables the module sets, by what turns each on. pam_env
  # puts them in the user manager's environment too, and so in user services
  # and D-Bus-activated apps; tabs' login shells read them from /etc/profile.
  sessionEnvs = [
    {
      on = cfg.gui.enable;
      vars.NIXOS_OZONE_WL = "1";
    }
    # The video desktop's clients get theirs from sway, which picks it when it starts.
    {
      on = waylandBackend;
      vars.WAYLAND_DISPLAY = waylandDisplay;
    }
    # Mesa's WSI copies each frame into a wl_shm buffer, the only kind the compositor takes.
    {
      on = cfg.gpu.enable;
      vars.MESA_VK_WSI_DEBUG = "sw";
    }
  ];

  notifydUnit = "pocketnix-notifyd.service";
  notifydService = pkgs.writeTextDir "share/dbus-1/services/org.freedesktop.Notifications.service" ''
    [D-BUS Service]
    Name=org.freedesktop.Notifications
    Exec=${guestExe} notifyd
    SystemdService=${notifydUnit}
  '';

  # What Android opens instead of the guest (integrations.xdgOpen).
  openTypes =
    map (s: "x-scheme-handler/${s}") ["http" "https" "mailto" "tel" "geo"]
    ++ ["text/html" "application/pdf" "image/png" "image/jpeg" "image/gif" "image/webp" "image/svg+xml" "video/mp4" "video/webm" "audio/mpeg" "audio/ogg" "audio/flac"];
  openDesktop = pkgs.writeTextDir "share/applications/pocketnix-open.desktop" ''
    [Desktop Entry]
    Type=Application
    Name=Open on Android
    Exec=${guestExe} open %u
    MimeType=${lib.concatMapStrings (t: "${t};") openTypes}
    NoDisplay=true
  '';

  portalBusName = "org.freedesktop.impl.portal.desktop.pocketnix";
  portalOn = cfg.integrations.portal || cfg.host.colorScheme;
  portalInterfaces =
    lib.optional cfg.integrations.portal "org.freedesktop.impl.portal.FileChooser"
    ++ lib.optional cfg.host.colorScheme "org.freedesktop.impl.portal.Settings";
  # The portal definition and its D-Bus activation.
  portalPackage = pkgs.runCommand "pocketnix-portal" {} ''
    mkdir -p $out/share/xdg-desktop-portal/portals $out/share/dbus-1/services
    cat > $out/share/xdg-desktop-portal/portals/pocketnix.portal <<EOF
    [portal]
    DBusName=${portalBusName}
    Interfaces=${lib.concatStringsSep ";" portalInterfaces}
    EOF
    cat > $out/share/dbus-1/services/${portalBusName}.service <<EOF
    [D-BUS Service]
    Name=${portalBusName}
    Exec=${lib.getExe' cfg.package "pocketnix-guest"} portal
    SystemdService=pocketnix-portal.service
    EOF
  '';
in {
  config = mkIf cfg.enable (mkMerge [
    (mkIf (cfg.storage.cacheDays != null) (let
      days = toString cfg.storage.cacheDays;
      homes = lib.unique ["/root" config.users.users.${cfg.user}.home];
    in {
      systemd.tmpfiles.rules =
        lib.concatMap (home: [
          "e ${home}/.cache - - - ${days}d"
          "x ${home}/.cache/nix/tarball-cache"
        ])
        homes;
      systemd.services.pocketnix-tarball-cache = {
        description = "Delete Nix's fetched-source caches older than ${days} days";
        startAt = "daily";
        serviceConfig = {
          Type = "oneshot";
          Nice = 19;
          IOSchedulingClass = "idle";
        };
        path = [pkgs.coreutils];
        script = ''
          for c in ${lib.concatMapStringsSep " " (h: lib.escapeShellArg "${h}/.cache/nix/tarball-cache") homes}; do
            [ -d "$c" ] || continue
            # Its birth time; ext4 has one, %Y stands in where it doesn't.
            born=$(stat -c %W "$c"); [ "$born" -gt 0 ] || born=$(stat -c %Y "$c")
            if [ $(($(date +%s) - born)) -gt $((${days} * 86400)) ]; then
              echo "deleting $c"
              rm -rf "$c"
            fi
          done
        '';
      };
      systemd.timers.pocketnix-tarball-cache.timerConfig.Persistent = true;
    }))

    (mkIf cfg.integrations.portal {
      xdg.portal.config.common."org.freedesktop.impl.portal.FileChooser" = mkDefault "pocketnix";
    })

    (mkIf cfg.host.colorScheme {
      # The portal asks each in turn until one answers: pocketnix knows only light or dark.
      xdg.portal.config.common."org.freedesktop.impl.portal.Settings" = mkDefault ["pocketnix" "*"];
    })

    (mkIf portalOn {
      xdg.portal.extraPortals = [portalPackage];
      # xdg-desktop-portal 1.22 is Requisite on graphical-session.target (a drop-in does not clear it),
      # which only a unit that binds to it can start; this is nixos-fake-graphical-session's recipe.
      systemd.user.targets.pocketnix-graphical-session = {
        description = "Graphical session for xdg-desktop-portal";
        bindsTo = ["graphical-session.target"];
        wantedBy = ["default.target"];
      };
      systemd.user.services.pocketnix-portal = {
        description = "pocketnix's xdg-desktop-portal backend";
        serviceConfig = {
          Type = "dbus";
          BusName = portalBusName;
          ExecStart = lib.escapeShellArgs ([guestExe "portal"] ++ lib.optionals cfg.host.colorScheme ["--host-state" wire.paths.hostState]);
        };
      };
    })

    (mkIf cfg.power.wakeLocks.enable {
      # Without polkit logind refuses every inhibitor but root's; with it,
      # the tabs (no logind session) still count as "any" and are refused.
      security.polkit.enable = mkDefault true;
      security.polkit.extraConfig = lib.mkIf (cfg.user != "root") ''
        polkit.addRule(function(action, subject) {
          if ((action.id == "org.freedesktop.login1.inhibit-block-sleep" ||
               action.id == "org.freedesktop.login1.inhibit-block-idle") &&
              subject.user == ${builtins.toJSON cfg.user}) {
            return polkit.Result.YES;
          }
        });
      '';
      warnings = lib.optional (!config.security.polkit.enable && cfg.user != "root") "pocketnix.guest.power.wakeLocks: without polkit only root's sleep inhibitors keep the phone awake";
    })

    (mkIf cfg.integrations.notifications {
      environment.systemPackages = [pkgs.libnotify];
      services.dbus.packages = [notifydService];
      systemd.user.services.pocketnix-notifyd = {
        description = "pocketnix notifications on Android";
        serviceConfig = {
          Type = "dbus";
          BusName = "org.freedesktop.Notifications";
          ExecStart = "${guestExe} notifyd";
        };
      };
    })

    (let
      on = lib.foldl' (vars: e: vars // lib.optionalAttrs e.on e.vars) {} sessionEnvs;
      # Each of them the system sets, this module or not.
      kept = lib.concatStringsSep "," (lib.attrNames config.environment.sessionVariables);
      systemctl = "${config.systemd.package}/bin/systemctl";
    in {
      environment.sessionVariables = on;
      # A switch finds the user manager running, its environment set by pam_env
      # when it started. The manager's POCKETNIX_SESSION_ENV lists what this
      # set, so a switch turning an option off unsets only what the module set.
      system.userActivationScripts.pocketnix-env = ''
        was=$(${systemctl} --user show-environment | ${pkgs.gnused}/bin/sed -n 's/^POCKETNIX_SESSION_ENV=//p')
        for n in ''${was//,/ }; do
          case ",${kept}," in
            *",$n,"*) ;;
            *) ${systemctl} --user unset-environment "$n" ;;
          esac
        done
        ${
          if on == {}
          then "${systemctl} --user unset-environment POCKETNIX_SESSION_ENV"
          else "${systemctl} --user set-environment ${lib.escapeShellArgs (lib.mapAttrsToList (n: v: "${n}=${v}") on)} POCKETNIX_SESSION_ENV=${lib.concatStringsSep "," (lib.attrNames on)}"
        }
      '';
    })

    (mkIf cfg.integrations.xdgOpen {
      environment.systemPackages = [openDesktop];
      xdg.mime.defaultApplications = lib.genAttrs openTypes (_: mkDefault "pocketnix-open.desktop");
    })
  ]);
}
