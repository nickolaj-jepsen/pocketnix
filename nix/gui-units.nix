# What the guest module and a remote's modules share: the agent's config and
# the compositor's user units. Plain functions of plain data, so a module of
# any kind can render them; units are in the shape of NixOS's `systemd.user`.
{
  lib,
  pkgs,
}: let
  wire = import ./wire.nix;
  # In the user's runtime directory, where the agent dials it.
  guiSocketName = (wire.values wire.paths.sockets).GUISocket;
  fdNames = wire.values wire.paths.fdNames;

  # The agent's config file (`File` in go/internal/agent). `cfg` has the shape of
  # `pocketnix.guest`'s options; a null `audioPipe` serves no sound, and
  # `adhocProfile` is the managed guest's.
  agentConfig = {
    cfg,
    hostname,
    fontFile ? null,
    audioPipe ? null,
    adhocProfile ? null,
  }: let
    upd = cfg.updates;
    inherit (cfg) gui;
  in
    {
      inherit (cfg) user;
      inherit hostname;
      forwards =
        lib.mapAttrsToList (name: f: {
          inherit name;
          inherit (f) guestPort hostPort lan protocol;
        })
        cfg.forwards;
      forwardOffers = {inherit (cfg.forwardOffers) enable lan;};
      terminal = {
        profiles = lib.mapAttrsToList (name: p: {inherit name;} // lib.optionalAttrs (p.command != null) {inherit (p) command;}) cfg.terminal.profiles;
        inherit (cfg.terminal) defaultProfile;
        extraKeys = map (map (k: lib.filterAttrs (_: v: v != null) k)) cfg.terminal.extraKeys;
        theme =
          {inherit (cfg.terminal.theme) colors;}
          // lib.optionalAttrs (fontFile != null) {font = "${fontFile}";};
        snippets =
          lib.mapAttrsToList (name: s: {
            inherit name;
            inherit (s) command submit;
          })
          cfg.terminal.snippets;
      };
      updates =
        lib.optionalAttrs (upd.buildHost.host != null) {
          buildHost =
            {inherit (upd.buildHost) host installable;}
            // lib.optionalAttrs (upd.buildHost.sshKey != null) {inherit (upd.buildHost) sshKey;};
        }
        // lib.optionalAttrs (upd.published.url != null) {published = {inherit (upd.published) url;};}
        // lib.optionalAttrs (upd.checkInterval != null) {inherit (upd) checkInterval;}
        // lib.optionalAttrs (upd.keepGenerations != null) {inherit (upd) keepGenerations;};
      share = lib.filterAttrs (_: v: v != null) {inherit (cfg.share) directory command;};
      power.wakeLocks = {inherit (cfg.power.wakeLocks) enable ignore;};
      host = {inherit (cfg.host) timeZone;};
    }
    // lib.optionalAttrs (cfg.terminal.historyFile != null) {history = cfg.terminal.historyFile;}
    // lib.optionalAttrs (cfg.terminal.detachedTimeout != null) {detachedTimeout = cfg.terminal.detachedTimeout;}
    // lib.optionalAttrs (cfg.files.root != null) {filesRoot = cfg.files.root;}
    // lib.optionalAttrs (cfg.jobs != {}) {
      jobs =
        lib.mapAttrsToList (name: j: {
          inherit name;
          inherit (j) unit conditions minInterval maxRuntime;
        })
        cfg.jobs;
    }
    // lib.optionalAttrs (cfg.hostFolders.mountPoint != null) {hostFolders = {inherit (cfg.hostFolders) mountPoint;};}
    // lib.optionalAttrs cfg.managed.enable {
      managed = {
        inherit (cfg.managed) flake cpuQuota;
        attr = hostname;
        inherit adhocProfile;
      };
    }
    // lib.optionalAttrs gui.enable {
      gui = {
        enable = true;
        inherit (gui) defaults backends;
        appDefaults = lib.mapAttrs (_: a: lib.filterAttrs (_: v: v != null) {inherit (a) size input;}) gui.appDefaults;
      };
      guiSocket = guiSocketName;
    }
    // lib.optionalAttrs (gui.enable && audioPipe != null) {inherit audioPipe;}
    // lib.optionalAttrs cfg.gpu.enable {gpu = true;};

  # A remote's config: the phone mustn't rebuild, power off or re-time the
  # machine. Nor does it get the machine's sessions kept awake, or its listeners
  # offered, or units run. `settings` are `File`'s other fields (terminal, forwards, share, …),
  # and can't turn those back on, nor make the machine managed by the phone. Without
  # a user, sessions are the agent's own user; without a hostname, the agent asks
  # the system.
  remoteAgentConfig = {
    hostname ? null,
    detachedTimeout ? null,
    gui ? true,
    settings ? {},
  }:
    lib.recursiveUpdate
    (lib.recursiveUpdate
      (removeAttrs (agentConfig {
        inherit hostname;
        cfg = {
          user = null;
          forwards = {};
          forwardOffers = {
            enable = false;
            lan = false;
          };
          terminal = {
            profiles.shell.command = null;
            defaultProfile = "shell";
            extraKeys = [];
            theme.colors = {};
            snippets = {};
            historyFile = null;
            inherit detachedTimeout;
          };
          updates = {
            buildHost.host = null;
            published.url = null;
            checkInterval = null;
            keepGenerations = null;
          };
          share = {
            directory = null;
            command = null;
          };
          files.root = null;
          hostFolders.mountPoint = null;
          jobs = {};
          managed.enable = false;
          gpu.enable = false;
          power.wakeLocks = {
            enable = false;
            ignore = [];
          };
          host.timeZone = false;
          gui = {
            enable = gui;
            backends = ["wayland"];
            defaults = {};
            appDefaults = {};
          };
        };
      }) (["user"] ++ lib.optional (hostname == null) "hostname"))
      (removeAttrs settings ["managed" "jobs"]))
    {
      forwardOffers.enable = false;
      updates.disabled = true;
      power.wakeLocks.enable = false;
      host.timeZone = false;
    };

  # The compositor's sockets and services. `environment` and `unitConfig` go on
  # each unit they apply to, over what a guest wants of them.
  guiUnits = {
    compositor,
    guestExe,
    guestSocket,
    waylandDisplay,
    environment ? {},
    unitConfig ? {},
    # The program that encodes per-window video (`pocketnix-video-encoder`), or none for no such video.
    videoEncoder ? null,
  }: {
    # A client or the app connecting starts the compositor, which holds both
    # sockets: clients outlive the app's connection.
    sockets = {
      pocketnix-gui = {
        description = "pocketnix GUI socket";
        wantedBy = ["sockets.target"];
        inherit unitConfig;
        socketConfig = {
          ListenStream = "%t/${guiSocketName}";
          FileDescriptorName = fdNames.FD_GUI;
          SocketMode = "0600";
          Service = "pocketnix-compositor.service";
        };
      };
      pocketnix-wayland = {
        description = "pocketnix Wayland socket";
        wantedBy = ["sockets.target"];
        inherit unitConfig;
        socketConfig = {
          ListenStream = "%t/${waylandDisplay}";
          FileDescriptorName = fdNames.FD_WAYLAND;
          SocketMode = "0600";
          Service = "pocketnix-compositor.service";
        };
      };
    };
    services = {
      pocketnix-compositor = {
        description = "pocketnix Wayland compositor";
        requires = ["pocketnix-gui.socket" "pocketnix-wayland.socket"];
        after = ["pocketnix-gui.socket" "pocketnix-wayland.socket"];
        # Its clients die with it: a switch mustn't close every window. Newer
        # switch-to-configuration restarts changed user units too.
        restartIfChanged = false;
        # Apps' Exec and TryExec resolve through the user manager's PATH (the
        # profiles, from pam_env), which a unit's own PATH would replace.
        enableDefaultPath = false;
        inherit environment unitConfig;
        serviceConfig = {
          ExecStart = lib.escapeShellArgs ([(lib.getExe' compositor "pocketnix-compositor") "--guest-socket" guestSocket] ++ lib.optionals (videoEncoder != null) ["--video-encoder" videoEncoder]);
          # Rescans the app list.
          ExecReload = "${pkgs.coreutils}/bin/kill -HUP $MAINPID";
          Sockets = ["pocketnix-gui.socket" "pocketnix-wayland.socket"];
        };
      };
      # Started with the compositor, not by default.target: dialing the Wayland
      # socket would socket-activate the compositor at every boot.
      pocketnix-clipboard = {
        description = "pocketnix clipboard between Wayland apps and Android";
        wantedBy = ["pocketnix-compositor.service"];
        bindsTo = ["pocketnix-compositor.service"];
        partOf = ["pocketnix-compositor.service"];
        after = ["pocketnix-compositor.service"];
        path = [pkgs.wl-clipboard];
        environment = environment // {WAYLAND_DISPLAY = waylandDisplay;};
        inherit unitConfig;
        serviceConfig = {
          ExecStart = "${guestExe} clipboard";
          Restart = "on-failure";
          RestartSec = 1;
        };
      };
    };
    # Started by each boot and switch in a user's manager: a switch turning the
    # GUI on finds the manager running, and an older switch-to-configuration
    # starts no new user units. A running compositor rescans the apps the switch
    # changed. Takes the path of `systemctl`.
    activation = systemctl: ''
      ${systemctl} --user start --no-block pocketnix-gui.socket pocketnix-wayland.socket
      if ${systemctl} --user --quiet is-active pocketnix-compositor.service; then
        ${systemctl} --user reload --no-block pocketnix-compositor.service || true
      fi
    '';
  };

  # The video backend's units (docs/video-protocol.md): the bridge, socket-activated by the agent's
  # first stream, and the desktop it starts, which holds sway and its clients. `unitConfig` goes on
  # each unit. The desktop's runtime directory is the bridge's way to learn the desktop's Wayland
  # socket, since sway takes the first free one.
  videoUnits = {
    bridge,
    swayConfig,
    sway,
    guestExe,
    systemd,
    # The touch helper's socket, or null for a desktop without touch.
    touchSocket ? null,
    unitConfig ? {},
  }: let
    desktopUnit = "pocketnix-desktop";
    runtimeDir = desktopUnit;
    envFile = "%t/${runtimeDir}/env";
    # sway's `exec` runs it once the socket exists; INVOCATION_ID is the unit's, new with each start.
    ready = pkgs.writeShellScript "pocketnix-desktop-ready" ''
      dir=$XDG_RUNTIME_DIR/${runtimeDir}
      printf 'WAYLAND_DISPLAY=%s\nPOCKETNIX_DESKTOP_INSTANCE=%s\n' "$WAYLAND_DISPLAY" "$INVOCATION_ID" > "$dir/env.new"
      ${pkgs.coreutils}/bin/mv "$dir/env.new" "$dir/env"
      exec ${systemd}/bin/systemd-notify --ready
    '';
    config = pkgs.writeText "pocketnix-desktop-sway.conf" ''
      exec ${ready}
      include ${swayConfig}
    '';
  in {
    sockets.pocketnix-video = {
      description = "pocketnix video bridge socket";
      wantedBy = ["sockets.target"];
      inherit unitConfig;
      socketConfig = {
        ListenStream = "%t/${(wire.values wire.paths.sockets).VideoSocket}";
        SocketMode = "0600";
      };
    };
    services = {
      pocketnix-video = {
        description = "pocketnix video bridge";
        requires = ["pocketnix-video.socket"];
        after = ["pocketnix-video.socket"];
        # Its stream would only redial, but there's nothing a running one needs from a switch.
        restartIfChanged = false;
        inherit unitConfig;
        serviceConfig.ExecStart = lib.escapeShellArgs ([
            (lib.getExe bridge)
            "--systemctl"
            "${systemd}/bin/systemctl"
            "--desktop-unit"
            "${desktopUnit}.service"
            "--desktop-env"
            envFile
            "--input-ready"
            "%t/${runtimeDir}/input-ready"
          ]
          ++ lib.optionals (touchSocket != null) ["--touch-socket" touchSocket]);
      };
      ${desktopUnit} = {
        description = "pocketnix's headless desktop";
        # Its clients die with it: a switch mustn't close every app.
        restartIfChanged = false;
        # Apps resolve through the user manager's PATH, as the compositor's do.
        enableDefaultPath = false;
        environment = {
          # The touch helper's touchscreen is the libinput backend's one device, and may be absent;
          # with no session, libseat's noop backend opens it directly.
          WLR_BACKENDS = "headless,libinput";
          WLR_RENDERER = "pixman";
          WLR_LIBINPUT_NO_DEVICES = "1";
          LIBSEAT_BACKEND = "noop";
          SWAYSOCK = "%t/${runtimeDir}/sway.sock";
          XDG_CURRENT_DESKTOP = "sway";
          XDG_SESSION_TYPE = "wayland";
        };
        inherit unitConfig;
        serviceConfig = {
          Type = "notify";
          # sway's `exec` child says when, not sway.
          NotifyAccess = "all";
          # The app waits on the answer to its Hello.
          TimeoutStartSec = 20;
          ExecStart = lib.escapeShellArgs [(lib.getExe' sway "sway") "-c" config];
          RuntimeDirectory = runtimeDir;
          RuntimeDirectoryMode = "0700";
          # The user manager's, which a wlroots compositor would take for a parent display.
          UnsetEnvironment = ["WAYLAND_DISPLAY" "DISPLAY"];
        };
      };
      # The compositor's bridge's twin, on this display: with both up, a copy on either reaches the other
      # through the agent's clipboard, which each follows.
      pocketnix-desktop-clipboard = {
        description = "pocketnix clipboard between the headless desktop and Android";
        wantedBy = ["${desktopUnit}.service"];
        bindsTo = ["${desktopUnit}.service"];
        partOf = ["${desktopUnit}.service"];
        after = ["${desktopUnit}.service"];
        path = [pkgs.wl-clipboard];
        inherit unitConfig;
        serviceConfig = {
          ExecStart = "${guestExe} clipboard";
          EnvironmentFile = envFile;
          Restart = "on-failure";
          RestartSec = 1;
        };
      };
    };
    # As `guiUnits`' activation.
    activation = systemctl: ''
      ${systemctl} --user start --no-block pocketnix-video.socket
    '';
  };

  # A remote's agent and compositor as one user's units. `configPath` is the
  # agent's config at a path a switch doesn't move, so reloading the agent is
  # enough to apply it. `unitConfig` goes on each unit.
  remoteUnits = {
    package,
    compositor,
    configPath,
    unitConfig ? {},
  }: let
    guestExe = lib.getExe' package "pocketnix-guest";
  in {
    agent = {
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
          (lib.getExe' package "pocketnix-agent")
          "--config"
          configPath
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
    # config reloads it live. Takes the path of `systemctl`.
    agentActivation = systemctl: ''
      ${systemctl} --user start --no-block pocketnix-agent.service
      ${systemctl} --user reload --no-block pocketnix-agent.service || true
    '';
    gui = guiUnits {
      inherit compositor guestExe unitConfig;
      guestSocket = "%t/${remote.guestSocket}";
      inherit (remote) waylandDisplay;
      environment.POCKETNIX_GUEST_SOCKET = "%t/${remote.guestSocket}";
    };
    # Only the guest command: no xdg-open, since the machine's apps open on the machine.
    guestTools = pkgs.runCommand "pocketnix-guest-tools" {} ''
      mkdir -p $out/bin
      ln -s ${guestExe} $out/bin/pocketnix-guest
    '';
  };

  remote = wire.paths.remote;
  # time.ParseDuration's syntax without a sign: the agent refuses negative intervals.
  goDuration = "0|(([0-9]+(\\.[0-9]*)?|\\.[0-9]+)(ns|us|µs|μs|ms|s|m|h))+";
in {
  inherit agentConfig remoteAgentConfig guiUnits videoUnits remoteUnits remote goDuration;
}
