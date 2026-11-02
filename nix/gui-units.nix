# What the guest module and a remote's modules share: the agent's config and
# the compositor's user units. Plain functions of plain data, so a module of
# any kind can render them; units are in the shape of NixOS's `systemd.user`.
{
  lib,
  pkgs,
}: let
  # In the user's runtime directory, where the agent dials it.
  guiSocketName = "pocketnix-gui.sock";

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
    gui = cfg.gui;
  in
    {
      user = cfg.user;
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
    // lib.optionalAttrs (cfg.files.root != null) {filesRoot = cfg.files.root;}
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
        inherit (gui) defaults;
        appDefaults = lib.mapAttrs (_: a: lib.filterAttrs (_: v: v != null) {inherit (a) size input;}) gui.appDefaults;
      };
      guiSocket = guiSocketName;
    }
    // lib.optionalAttrs (gui.enable && audioPipe != null) {inherit audioPipe;}
    // lib.optionalAttrs cfg.gpu.enable {gpu = true;};

  # A remote's config: the phone mustn't rebuild, power off or re-time the
  # machine. Nor does it get the machine's sessions kept awake, or its listeners
  # offered. `settings` are `File`'s other fields (terminal, forwards, share, …),
  # and can't turn those back on. Without a user, sessions are the agent's own
  # user; without a hostname, the agent asks the system.
  remoteAgentConfig = {
    hostname ? null,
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
          managed.enable = false;
          gpu.enable = false;
          power.wakeLocks = {
            enable = false;
            ignore = [];
          };
          host.timeZone = false;
          gui = {
            enable = gui;
            defaults = {};
            appDefaults = {};
          };
        };
      }) (["user"] ++ lib.optional (hostname == null) "hostname"))
      settings)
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
          FileDescriptorName = "gui";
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
          FileDescriptorName = "wayland";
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
          ExecStart = lib.escapeShellArgs [(lib.getExe' compositor "pocketnix-compositor") "--guest-socket" guestSocket];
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

  # Where a remote's sockets are, under $XDG_RUNTIME_DIR. The GUI's and Wayland's
  # stay outside `pocketnix/`, which goes when the agent's unit stops: windows
  # outlive the agent. A machine's own desktop may hold `wayland-0`.
  remote = {
    dir = "pocketnix";
    agentSocket = "pocketnix/agent.sock";
    guestSocket = "pocketnix/guest.sock";
    waylandDisplay = "pocketnix-wayland";
  };
in {
  inherit agentConfig remoteAgentConfig guiUnits remoteUnits remote;
}
