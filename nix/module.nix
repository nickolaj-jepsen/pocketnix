# What a NixOS guest provides to the pocketnix app: the agent the app dials
# over vsock with the terminal configuration it serves, and (avf.enable) the
# AVF platform: Google's guest kernel, the raw disk image u-boot boots,
# first-boot setup and a login on the hvc0 console (the app's recovery tab).
{self}: {
  config,
  lib,
  pkgs,
  ...
}: let
  cfg = config.pocketnix.guest;
  inherit (lib) mkIf mkDefault mkAfter mkMerge;

  wire = import ./wire.nix;
  sockets = wire.values wire.paths.sockets;
  shared = import ./gui-units.nix {inherit lib pkgs;};
  upd = cfg.updates;
  inherit (cfg) gui;
  theme = cfg.terminal.theme;
  adhocProfile = ".local/state/nix/profiles/pocketnix-adhoc";
  guestSocket = sockets.GuestSocket;
  # The agent's --prune-marker: outside /run/pocketnix, which systemd empties
  # whenever the agent stops, restarts included, so a restart would prune again.
  pruneMarker = "/run/pocketnix-pruned";
  # PipeWire's pipe sink writes the guest's sound here, and the agent streams it to the app.
  # Outside /run/pocketnix, which the agent's restarts recreate under PipeWire.
  audioPipe = "/run/pocketnix-audio";
  videoBackend = gui.enable && lib.elem "video" gui.backends;

  agentConfig = shared.agentConfig {
    inherit cfg fontFile adhocProfile;
    hostname = config.networking.hostName;
    audioPipe =
      if config.services.pipewire.enable
      then audioPipe
      else null;
  };

  # The app takes one file; a family resolves to its file in the package.
  fontFile =
    if theme.font != null
    then theme.font
    else if theme.fontFamily == null
    then null
    else
      pkgs.runCommand "pocketnix-terminal-font" {nativeBuildInputs = [pkgs.fontconfig];} ''
        export FONTCONFIG_FILE=${pkgs.makeFontsConf {fontDirectories = [theme.fontFamily.package];}} HOME=$TMPDIR
        file=$(fc-match -f '%{file}' ${lib.escapeShellArg "${theme.fontFamily.family}:style=${theme.fontFamily.style}"})
        case $file in ${theme.fontFamily.package}/*) ;; *) echo "no ${lib.escapeShellArg theme.fontFamily.family} in ${theme.fontFamily.package} (fontconfig offered $file)" >&2; exit 1 ;; esac
        cp "$file" $out
      '';

  # Only the guest command on PATH, not the agent or the host CLI.
  guestTools = pkgs.runCommand "pocketnix-guest-tools" {} ''
    mkdir -p $out/bin
    ln -s ${lib.getExe' cfg.package "pocketnix-guest"} $out/bin/pocketnix-guest
    ${lib.optionalString cfg.integrations.xdgOpen "ln -s ${lib.getExe' cfg.package "pocketnix-guest"} $out/bin/xdg-open"}
  '';

  agentConfigFile = (pkgs.formats.json {}).generate "pocketnix-agent.json" agentConfig;

  colorKey = (wire.values wire.agent.theme).COLOR_KEY;
  # TCP and UDP ports are separate spaces: a forward of each may share a number.
  hostPorts = lib.mapAttrsToList (_: f: "${f.protocol}/${toString f.hostPort}") cfg.forwards;
  jobNames = wire.values wire.agent.jobNames;
  badJobs = lib.filter (n: builtins.match jobNames.JobNamePattern n == null) (lib.attrNames cfg.jobs);
  # A duration of nothing but zeros.
  timelessJobs = lib.attrNames (lib.filterAttrs (_: j: builtins.match "[^1-9]*" j.maxRuntime != null) cfg.jobs);
  badColors = lib.filter (k: builtins.match colorKey k == null) (lib.attrNames theme.colors);
in {
  imports = [
    (import ./sandbox.nix {inherit self;})
    (import ./guest/options.nix {inherit self;})
    (import ./guest/image.nix {inherit self;})
    (import ./guest/managed.nix {inherit self;})
    ./guest/gui.nix
    ./guest/integrations.nix
    (lib.mkRenamedOptionModule ["pocketnix" "guest" "integrations" "notifySend"] ["pocketnix" "guest" "integrations" "notifications"])
  ];

  config = mkIf cfg.enable (mkMerge [
    {
      assertions = [
        {
          assertion = cfg.terminal.profiles ? ${cfg.terminal.defaultProfile};
          message = "pocketnix.guest.terminal.defaultProfile `${cfg.terminal.defaultProfile}` is not a profile";
        }
        {
          assertion = theme.font == null || theme.fontFamily == null;
          message = "pocketnix.guest.terminal.theme: set font or fontFamily, not both";
        }
        {
          assertion = upd.buildHost.host != null -> upd.buildHost.installable != null;
          message = "pocketnix.guest.updates.buildHost.host needs buildHost.flake (or buildHost.installable)";
        }
        {
          assertion = upd.buildHost.host != null && upd.buildHost.sshKey == "/etc/ssh/ssh_host_ed25519_key" -> config.services.openssh.enable;
          message = "pocketnix.guest.updates.buildHost: the default sshKey is sshd's host key; enable services.openssh or set buildHost.sshKey";
        }
        {
          assertion = cfg.user == "root" || config.users.users ? ${cfg.user};
          message = "pocketnix.guest.user `${cfg.user}` is not in users.users";
        }
        {
          # It goes unquoted into the touch device's udev rule, which only the video backend has;
          # `UserNamePattern` holds no character a RUN string or a shell would read otherwise.
          assertion = !videoBackend || builtins.match (wire.values wire.agent.selections).UserNamePattern cfg.user != null;
          message = "pocketnix.guest.user `${cfg.user}` must match ${(wire.values wire.agent.selections).UserNamePattern} with the video backend";
        }
        {
          assertion = lib.allUnique hostPorts;
          message = "pocketnix.guest.forwards: two forwards of one protocol share a hostPort";
        }
        {
          assertion = badColors == [];
          message = "pocketnix.guest.terminal.theme.colors: unknown ${toString badColors} (foreground, background, cursor, color0 to color255)";
        }
        {
          assertion = badJobs == [];
          message = "pocketnix.guest.jobs: a name has letters, digits, _ and -, unlike ${lib.concatMapStringsSep ", " builtins.toJSON badJobs}";
        }
        {
          assertion = timelessJobs == [];
          message = "pocketnix.guest.jobs: maxRuntime is zero for ${toString timelessJobs}";
        }
        {
          assertion = cfg.avf.enable -> pkgs.stdenv.hostPlatform.isAarch64;
          message = "pocketnix.guest.avf.enable needs an aarch64-linux guest (Google's kernel is arm64); turn it off for other hypervisors";
        }
      ];
      warnings = lib.optional (cfg.avf.enable && lib.any (lib.hasPrefix "tcp:") cfg.agent.listen) "pocketnix.guest.agent.listen has a TCP listener on an AVF guest: anyone who reaches it gets a shell";

      boot.kernelModules = ["vmw_vsock_virtio_transport" "fuse"];
      environment.etc."pocketnix/agent.json".source = agentConfigFile;
      # Above xdg-utils, which a desktop-ish config may pull in.
      environment.systemPackages = [(lib.hiPrio guestTools)];
      # Bash's /etc/bashrc runs promptInit before this; zsh's runs it after, and its hook re-appends its mark each prompt. Set whether or not the shell's own module is enabled: it reads them only when it is.
      programs = lib.mkIf cfg.terminal.shellIntegration (lib.genAttrs ["bash" "zsh" "fish"] (shell: {
        interactiveShellInit = lib.mkAfter "source ${cfg.package}/share/pocketnix/shell-integration/pocketnix.${shell}";
      }));
      environment.sessionVariables.BROWSER = mkIf cfg.integrations.xdgOpen (mkDefault "xdg-open");

      systemd.services.pocketnix-agent = {
        description = "pocketnix guest agent";
        wantedBy = ["multi-user.target"];
        after = ["systemd-modules-load.service"];
        # Terminal tabs run under the agent, and a switch is usually run from
        # one: restarting the agent mid-switch would kill the switch. Config
        # changes reload instead, and reach the app live.
        restartIfChanged = false;
        reloadTriggers = [agentConfigFile];
        # Updates: ssh to the build host, nix to fetch, systemd-run to switch, fstrim after pruning.
        path = [config.nix.package config.programs.ssh.package config.systemd.package pkgs.util-linux];
        serviceConfig = {
          ExecStart = lib.escapeShellArgs ([(lib.getExe' cfg.package "pocketnix-agent") "--guest-socket" guestSocket "--state-dir" "/var/lib/pocketnix" "--host-state" "/run/pocketnix/host.json" "--prune-marker" pruneMarker] ++ lib.optionals cfg.avf.enable ["--storage-balloon" "/"] ++ lib.concatMap (a: ["--listen" a]) cfg.agent.listen);
          RuntimeDirectory = "pocketnix";
          RuntimeDirectoryMode = "0755";
          StateDirectory = "pocketnix";
          StateDirectoryMode = "0700";
          ExecReload = "${lib.getExe' pkgs.coreutils "kill"} -HUP $MAINPID";
          Restart = "always";
          RestartSec = 1;
          # The app's only way into a wedged guest besides the console.
          OOMScoreAdjust = -1000;
        };
      };
    }

    {
      assertions = [
        {
          assertion = cfg.host.timeZone -> config.time.timeZone == null;
          message = "pocketnix.guest.host.timeZone follows the phone, time.timeZone fixes one: set time.timeZone = null or turn host.timeZone off";
        }
      ];
      # The agent starts and stops them from the phone's state.
      systemd.targets = lib.mapAttrs (_: description: {inherit description;}) {
        pocketnix-online = "The phone is online";
        pocketnix-unmetered = "The phone is on an unmetered network";
        pocketnix-charging = "The phone is on external power";
        pocketnix-power-save = "The phone is saving power";
      };
    }

    {
      # Tabs get no login session, so only lingering starts the user manager
      # and with it the session bus (/run/user/<uid>/bus) they and notifyd use.
      users.users.${cfg.user}.linger = mkDefault true;
    }
  ]);
}
