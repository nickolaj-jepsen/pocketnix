# What a NixOS guest provides to the pocketnix app: the agent the app dials
# over vsock with the terminal configuration it serves, and (avf.enable) the
# AVF platform: Google's guest kernel, the raw disk image u-boot boots,
# first-boot setup and a login on the hvc0 console (the app's recovery tab).
{self}: {
  config,
  options,
  lib,
  pkgs,
  extendModules,
  modulesPath,
  ...
}: let
  cfg = config.pocketnix.guest;
  inherit (lib) mkOption mkEnableOption mkIf mkDefault mkAfter mkMerge types;

  extraKey = types.submodule {
    options = {
      key = mkOption {
        type = types.str;
        description = "Termux extra-keys name (ESC, TAB, CTRL, ALT, UP, PGUP, F1, …) or a literal character.";
      };
      popup = mkOption {
        type = types.nullOr types.str;
        default = null;
        description = "Key sent on a swipe up from this one.";
      };
      label = mkOption {
        type = types.nullOr types.str;
        default = null;
        description = "Text shown on the button instead of the key's name.";
      };
    };
  };

  wire = import ./wire.nix;
  sockets = wire.values wire.paths.sockets;
  audio = wire.values wire.agent.audio;
  rootLabel = (wire.values wire.image.root).RootLabel;
  controlPort = toString (wire.values wire.agent.port).ControlPort;

  shared = import ./gui-units.nix {inherit lib pkgs;};
  agentConfig = shared.agentConfig {
    inherit cfg fontFile adhocProfile;
    hostname = config.networking.hostName;
    audioPipe =
      if config.services.pipewire.enable
      then audioPipe
      else null;
  };
  upd = cfg.updates;
  mgd = cfg.managed;
  # Relative to the user's home. Apps run without being kept live here; it's
  # emptied at boot, before the garbage collection.
  adhocProfile = ".local/state/nix/profiles/pocketnix-adhoc";
  # The flake a managed guest starts from.
  managedSeed = pkgs.runCommand "pocketnix-managed-seed" {} ''
    mkdir $out
    substitute ${./managed/flake.nix} $out/flake.nix --subst-var-by version ${lib.fileContents ../VERSION}
    cp ${./managed/configuration.nix} $out/configuration.nix
    echo '${builtins.toJSON mgd.selections}' > $out/pocketnix.json
  '';

  guestSocket = sockets.GuestSocket;

  # The agent's --prune-marker: outside /run/pocketnix, which systemd empties
  # whenever the agent stops, restarts included, so a restart would prune again.
  pruneMarker = "/run/pocketnix-pruned";

  # PipeWire's pipe sink writes the guest's sound here, and the agent streams it to the app.
  # Outside /run/pocketnix, which the agent's restarts recreate under PipeWire.
  audioPipe = "/run/pocketnix-audio";

  inherit (cfg) gui;
  waylandDisplay = sockets.WAYLAND_DISPLAY;
  waylandBackend = gui.enable && lib.elem "wayland" gui.backends;
  videoBackend = gui.enable && lib.elem "video" gui.backends;
  # The touch helper's (`pocketnix-touch`), which the video bridge connects to.
  touchSocket = "/run/pocketnix-touch.sock";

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
  # gui.defaults' options, or with inheriting an app's, where null takes the default.
  appSettings = inheriting: let
    opt = values: default: description:
      mkOption {
        type =
          if inheriting
          then types.nullOr (types.enum values)
          else types.enum values;
        default =
          if inheriting
          then null
          else default;
        description = description + lib.optionalString inheriting " Null inherits `gui.defaults`.";
      };
  in {
    size = opt ["phone" "compact" "desktop"] "phone" "Window scale: Android's density (phone), about 0.75 of it (compact) or about 0.5 (desktop).";
    input = opt ["touch" "pointer" "trackpad"] "touch" "What a touch becomes: Wayland touch, a pointer (tap clicks, long press right-clicks) or a trackpad's relative cursor.";
  };

  theme = cfg.terminal.theme;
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
  guestExe = lib.getExe' cfg.package "pocketnix-guest";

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
  agentConfigFile = (pkgs.formats.json {}).generate "pocketnix-agent.json" agentConfig;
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

  portalBusName = "org.freedesktop.impl.portal.desktop.pocketnix";
  # The portal definition and its D-Bus activation.
  portalPackage = pkgs.runCommand "pocketnix-portal" {} ''
    mkdir -p $out/share/xdg-desktop-portal/portals $out/share/dbus-1/services
    cat > $out/share/xdg-desktop-portal/portals/pocketnix.portal <<EOF
    [portal]
    DBusName=${portalBusName}
    Interfaces=org.freedesktop.impl.portal.FileChooser
    EOF
    cat > $out/share/dbus-1/services/${portalBusName}.service <<EOF
    [D-BUS Service]
    Name=${portalBusName}
    Exec=${lib.getExe' cfg.package "pocketnix-guest"} portal
    SystemdService=pocketnix-portal.service
    EOF
  '';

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

  colorKey = (wire.values wire.agent.theme).COLOR_KEY;
  inherit (shared) goDuration;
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
    (lib.mkRenamedOptionModule ["pocketnix" "guest" "integrations" "notifySend"] ["pocketnix" "guest" "integrations" "notifications"])
  ];

  options.pocketnix.guest = {
    enable = mkEnableOption "the pocketnix guest side";
    package = mkOption {
      type = types.package;
      # This flake's build, whose nixpkgs has the Go that go.mod wants; when
      # cross-compiling, this nixpkgs' build, as Go cross-compiles natively.
      default =
        if pkgs.stdenv.buildPlatform == pkgs.stdenv.hostPlatform && self.packages ? ${pkgs.stdenv.hostPlatform.system}
        then self.packages.${pkgs.stdenv.hostPlatform.system}.pocketnix
        else pkgs.callPackage ./go.nix {};
      defaultText = lib.literalExpression "pocketnix.packages.\${system}.pocketnix";
      description = "The pocketnix package providing `pocketnix-agent`.";
    };
    user = mkOption {
      type = types.str;
      default = "root";
      example = "alice";
      description = "User that the app's terminal tabs run as, and that the hvc0 console logs in.";
    };

    agent.listen = mkOption {
      type = types.listOf types.str;
      default = ["vsock:${controlPort}"];
      example = ["vsock:${controlPort}" "tcp:0.0.0.0:${controlPort}"];
      description = ''
        Addresses the agent serves. Only vsock is limited to the app: a TCP
        listener hands a shell to anyone who reaches it, so add one only for
        tests.
      '';
    };

    forwards = mkOption {
      default = {};
      example = lib.literalExpression ''
        {
          ssh = { guestPort = 22; hostPort = 2022; };
          mosh = { guestPort = 60001; protocol = "udp"; };
        }
      '';
      description = "Ports the app exposes on the phone, on 127.0.0.1 unless `lan` is set.";
      type = types.attrsOf (types.submodule ({config, ...}: {
        options = {
          guestPort = mkOption {
            type = types.port;
            description = "Port on the guest's 127.0.0.1.";
          };
          hostPort = mkOption {
            type = types.port;
            default = config.guestPort;
            defaultText = lib.literalExpression "guestPort";
            description = "Port the app listens on.";
          };
          lan = mkOption {
            type = types.bool;
            default = false;
            description = "Listen on every interface instead of 127.0.0.1.";
          };
          protocol = mkOption {
            type = types.enum ["tcp" "udp"];
            default = "tcp";
            description = ''
              What to forward. A UDP forward relays each phone-side client
              address over a stream of its own, dropped after 2 minutes of
              silence; it needs an app and agent that know UDP forwards.
            '';
          };
        };
      }));
    };

    forwardOffers = {
      enable = mkOption {
        type = types.bool;
        default = true;
        description = ''
          Offer a phone forward for each unprivileged TCP port that
          `pocketnix.guest.user` listens on where a forward reaches it (any
          address, or loopback), unless another user listens there too or it
          is already in `forwards`. The app asks in a notification and picks
          the phone port: the same one, or the next free one above it. An
          allowed forward lasts until its listener has been gone for a while
          or the guest reboots; put a port wanted for good in `forwards`.
          Turning this off withdraws the offers, and allowed forwards end as
          if their listeners had gone.
        '';
      };
      lan = mkOption {
        type = types.bool;
        default = false;
        description = "Allowed offers listen on every interface instead of 127.0.0.1, as a forward with `lan` does.";
      };
    };

    terminal = {
      profiles = mkOption {
        default = {shell = {};};
        description = "Kinds of terminal tab; each runs through the user's login shell.";
        type = types.attrsOf (types.submodule {
          options.command = mkOption {
            type = types.nullOr types.str;
            default = null;
            example = "tmux new-session -A -s main";
            description = "Command the tab runs (`$SHELL -l -c`); null runs the login shell itself.";
          };
        });
      };
      defaultProfile = mkOption {
        type = types.str;
        default = "shell";
        description = "Profile a new tab runs.";
      };
      extraKeys = mkOption {
        type = types.listOf (types.listOf (types.coercedTo types.str (key: {inherit key;}) extraKey));
        # The app's `defaultExtraKeys` copies this, for before the agent sends it.
        default = [
          [
            "ESC"
            "CTRL"
            "ALT"
            "TAB"
            "ARROWS"
            {
              key = "/";
              popup = "\\";
            }
            {
              key = "-";
              popup = "|";
            }
          ]
          ["HOME" "END" "PGUP" "PGDN" "DEL" "~" "_"]
        ];
        description = "Pages of keys above the keyboard, one row each, in Termux's extra-keys vocabulary; `ARROWS` is a pad of the four arrow keys.";
      };
      theme = {
        colors = mkOption {
          type = types.attrsOf (types.strMatching "#[0-9a-fA-F]{6}");
          default = {};
          example = {
            background = "#1e1e2e";
            foreground = "#cdd6f4";
            color1 = "#f38ba8";
          };
          description = "Terminal colors by Termux property name: foreground, background, cursor, color0 to color15.";
        };
        font = mkOption {
          type = types.nullOr types.path;
          default = null;
          example = lib.literalExpression ''"''${pkgs.jetbrains-mono}/share/fonts/truetype/JetBrainsMono-Regular.ttf"'';
          description = "TTF or OTF file the terminal renders with.";
        };
        fontFamily = mkOption {
          default = null;
          example = lib.literalExpression ''{ package = pkgs.nerd-fonts.jetbrains-mono; family = "JetBrainsMono Nerd Font Mono"; }'';
          description = "A font by family, found in its package with fontconfig; for `font` when you think in families.";
          type = types.nullOr (types.submodule {
            options = {
              package = mkOption {
                type = types.package;
                description = "Package holding the family's files.";
              };
              family = mkOption {
                type = types.str;
                description = "fontconfig family name.";
              };
              style = mkOption {
                type = types.str;
                default = "Regular";
                description = "fontconfig style.";
              };
            };
          });
        };
      };
      snippets = mkOption {
        default = {};
        example = {
          "Follow the journal" = "journalctl -f";
          "Attach zellij" = {
            command = "zellij attach --create main";
            submit = true;
          };
        };
        description = "Command-palette entries, listed above the shell history. A string is the command.";
        type = types.attrsOf (types.coercedTo types.str (command: {inherit command;}) (types.submodule {
          options = {
            command = mkOption {
              type = types.str;
              description = "Text typed into the tab.";
            };
            submit = mkOption {
              type = types.bool;
              default = false;
              description = "Press Enter after typing the command.";
            };
          };
        }));
      };
      detachedTimeout = mkOption {
        type = types.nullOr (types.strMatching goDuration);
        default = null;
        example = "12h";
        description = ''
          How long a terminal session may stay detached (a Go duration such as
          `12h`), counted from the moment the app's stream to it ended. The agent
          then ends it as closing its tab does. It also drops a session whose
          program has exited and that the app never reattached, which is otherwise
          kept until a reattach reads its exit. Null or a zero duration (`0`, `0s`)
          keeps both until the tab is closed in the app. The agent refuses a new session past a fixed number
          of sessions either way.
        '';
      };
      shellIntegration = mkOption {
        type = types.bool;
        default = true;
        description = ''
          Load the pocketnix shell hooks in interactive bash, zsh and fish, through
          `programs.<shell>.interactiveShellInit`: they report the working
          directory (OSC 7) and mark prompts and command output (OSC 133) for the
          app, and only append to the prompt a framework such as starship sets.
          They act only in the app's own sessions (where `POCKETNIX_TAB` is set)
          and never on a dumb terminal, so ssh logins and other terminals get no
          marks. Set it to false to load none; a shell that wants them anyway
          sources `share/pocketnix/shell-integration/pocketnix.<shell>` from the agent
          package, after its prompt framework's init. A fish of version 4 or later reports the same by itself, and
          this option doesn't stop it.
        '';
      };
      historyFile = mkOption {
        type = types.nullOr types.str;
        default = null;
        example = "/home/alice/.local/share/zsh/history";
        description = ''
          Shell history the command palette offers. Null reads the login
          shell's default file (bash, zsh or fish); zsh files are recognized
          by "zsh" in their name, fish files by ending in `fish_history`.
        '';
      };
    };

    updates = {
      buildHost = {
        host = mkOption {
          type = types.nullOr types.str;
          default = null;
          example = "alice@desktop";
          description = ''
            ssh destination of a build host: a machine with Nix that evaluates
            and builds this system, which the guest then copies (or
            substitutes, when the host pushes to a cache the guest uses).
            Port and the like belong in `programs.ssh.extraConfig`, and its
            host key in `programs.ssh.knownHosts`: the agent never prompts.
          '';
        };
        flake = mkOption {
          type = types.nullOr types.str;
          default = null;
          example = "github:alice/nixos";
          description = "Flake whose `nixosConfigurations.<hostName>` is this system; the build host refreshes it on every check.";
        };
        installable = mkOption {
          type = types.nullOr types.str;
          default =
            if upd.buildHost.flake == null
            then null
            else "${upd.buildHost.flake}#nixosConfigurations.${config.networking.hostName}.config.system.build.toplevel";
          defaultText = lib.literalExpression ''"''${flake}#nixosConfigurations.''${networking.hostName}.config.system.build.toplevel"'';
          description = "What the build host builds (`nix build --refresh <installable>`).";
        };
        sshKey = mkOption {
          type = types.nullOr types.str;
          default = "/etc/ssh/ssh_host_ed25519_key";
          description = "Identity the agent (as root) uses for the build host; null leaves it to ssh. The build host's user must trust its public key.";
        };
      };
      published.url = mkOption {
        type = types.nullOr (types.strMatching "https://.+");
        default = null;
        example = "https://ci.example.com/phone/toplevel";
        description = ''
          URL whose body is this system's toplevel store path, which CI
          publishes after pushing the closure to a binary cache the guest
          trusts. The guest only substitutes it. With a build host too, this
          is the fallback while the build host can't be reached.
        '';
      };
      checkInterval = mkOption {
        type = types.nullOr (types.strMatching goDuration);
        default = "6h";
        example = "30m";
        description = "How often the agent checks for a newer system in the background (a Go duration); null checks only when asked in the app.";
      };
      keepGenerations = mkOption {
        type = types.nullOr types.ints.unsigned;
        default = 0;
        example = 2;
        description = ''
          How many system generations to keep besides the running and the
          booted one. After each boot and each switch the agent deletes the
          rest and collects the store's garbage; null keeps every generation.
        '';
      };
    };

    managed = {
      enable = mkEnableOption ''
        a guest the phone manages: its system is the flake at `managed.flake`,
        configured from the app and rebuilt on the phone. `nixosModules.managed`
        turns it on'';
      flake = mkOption {
        type = types.str;
        default = "/etc/nixos";
        description = "The guest's own flake, whose `nixosConfigurations.<hostName>` the agent rebuilds; seeded on first boot when it has no flake.nix.";
      };
      selections = {
        user = mkOption {
          type = types.strMatching "|${(wire.values wire.agent.selections).UserNamePattern}";
          default = "";
          description = "The user the app set up; empty runs tabs as root until it has.";
        };
        keepGenerations = mkOption {
          type = types.ints.unsigned;
          default = 0;
          description = "The app's `updates.keepGenerations`.";
        };
        services = lib.genAttrs (lib.attrValues (wire.values wire.agent.services)) (name:
          mkOption {
            type = types.bool;
            default = false;
            description = "The app's ${name} switch.";
          });
      };
      cpuQuota = mkOption {
        type = types.strMatching "[0-9]+%";
        default = "200%";
        description = "CPU that evaluating and building the guest's system may use (systemd's `CPUQuota=`, 100% per core): the guest's vCPUs are the phone's.";
      };
    };

    integrations = {
      xdgOpen = mkOption {
        type = types.bool;
        default = true;
        description = ''
          Put an `xdg-open` on PATH (and default `$BROWSER` to it) that opens
          URLs, and files under `files.root`, on Android; and make Android the
          default (`xdg.mime.defaultApplications`) for web, mail, phone and map
          links and a few common file types, so `gio open` and GLib/Qt
          programs open there too.
        '';
      };
      notifications = mkOption {
        type = types.bool;
        default = true;
        description = ''
          Serve `org.freedesktop.Notifications` on the user's session bus
          (D-Bus-activated `pocketnix-guest notifyd`), so desktop notifications
          and libnotify's `notify-send` (installed) post Android notifications,
          with actions. `pocketnix-guest notify` works either way, also for
          root and system units, which have no session bus.
        '';
      };
      portal = mkOption {
        type = types.bool;
        default = config.xdg.portal.enable;
        defaultText = lib.literalExpression "config.xdg.portal.enable";
        description = ''
          Serve xdg-desktop-portal's FileChooser with Android's document
          pickers (`pocketnix-guest pick` and `save`), and make it the
          FileChooser in `xdg.portal.config.common`. Only GUI and Flatpak
          apps ask the portal. xdg-desktop-portal runs only inside
          `graphical-session.target`, so this starts that target at login,
          and with it any user unit bound to the target.
        '';
      };
    };

    share = {
      directory = mkOption {
        type = types.nullOr types.str;
        default = null;
        example = "Downloads";
        description = "Where Android's share sheet drops text and files: absolute, or relative to the user's home. Null is `~/Inbox`.";
      };
      command = mkOption {
        type = types.nullOr types.str;
        default = null;
        example = "notify-send shared";
        description = ''
          Run (by /bin/sh, as `pocketnix.guest.user`) on each delivered file, its path the
          last argument. Any Android app can deliver to it through the share sheet's activity,
          with no prompt, so the command must treat the file's name and content as untrusted.
        '';
      };
    };

    files.root = mkOption {
      type = types.nullOr types.str;
      default = null;
      example = "/home/alice/shared";
      description = "Directory the Files app and Android's file pickers see, read-write. Null is the user's home.";
    };

    power.wakeLocks = {
      enable = mkOption {
        type = types.bool;
        default = true;
        description = ''
          Keep the phone out of deep sleep while anything in the guest holds a
          logind sleep or idle inhibitor (`systemd-inhibit --what=sleep …`),
          as the app's notification then says. The app has a setting to
          refuse. Enables polkit, and lets `pocketnix.guest.user` take such
          inhibitors from the app's tabs, which have no logind session.
        '';
      };
      ignore = mkOption {
        type = types.listOf types.str;
        default = [];
        example = ["ModemManager"];
        description = "Inhibitors whose *who* is one of these never keep the phone awake: daemons that hold one for good.";
      };
    };

    storage.cacheDays = mkOption {
      type = types.nullOr types.ints.positive;
      default = 30;
      example = 7;
      description = ''
        Days a file in root's and `pocketnix.guest.user`'s `~/.cache` may go
        unused before systemd-tmpfiles deletes it. Nix's cache of fetched
        sources (`~/.cache/nix/tarball-cache`) is a git repository that
        deleting single files would break, and that grows with every nixpkgs
        a flake is evaluated at: it's deleted whole once it's this many days
        old, and fetched again when next needed. Null keeps both.
      '';
    };

    host.timeZone = mkOption {
      type = types.bool;
      default = config.time.timeZone == null;
      defaultText = lib.literalExpression "config.time.timeZone == null";
      description = ''
        Follow the phone's timezone (through timedated). The phone's network
        and power state are always there: `pocketnix-guest host` prints
        them, `/run/pocketnix/host.json` holds them, and the targets
        `pocketnix-online`, `pocketnix-unmetered`, `pocketnix-charging` and
        `pocketnix-power-save` are active while they hold, for units to
        `bindsTo`. Without the app, the guest counts as offline and on battery.
      '';
    };

    jobs = mkOption {
      default = {};
      example = lib.literalExpression ''
        {
          backup = {
            unit = "restic-backups-home.service";
            conditions = ["charging" "unmetered"];
            minInterval = "24h";
          };
        }
      '';
      description = ''
        Units the phone starts the VM for. Once `minInterval` has passed and the
        `conditions` hold, the app boots the guest without showing anything, runs
        the unit while the phone is kept awake, tells how it ended in a
        notification, and powers the VM off again unless you have used it
        meanwhile. A VM that is up already runs the job and stays up. Android
        allows this only with the app's battery use unrestricted, which the app
        asks for. A name has letters, digits, `_` and `-`.
      '';
      type = types.attrsOf (types.submodule ({name, ...}: {
        options = {
          unit = mkOption {
            type = types.strMatching jobNames.JobUnitPattern;
            default = "${name}.service";
            defaultText = lib.literalExpression ''"''${name}.service"'';
            example = "restic-backups-home.service";
            description = ''
              The system service to run, one that ends by itself, such as a
              `Type=oneshot`: a daemon, or a unit with `RemainAfterExit`, runs into
              `maxRuntime`. The job fails when the unit does, and also when a
              condition of the unit's own (`ConditionPathExists=` and the like)
              skips it. Nothing checks that the unit exists until the job runs.
            '';
          };
          conditions = mkOption {
            type = types.listOf (types.enum (lib.attrValues (wire.values wire.agent.jobConditions)));
            default = lib.attrValues (wire.values wire.agent.jobConditions);
            example = ["charging"];
            description = "What must hold on the phone, all of it, for the job to start: that it is on external power, or on an unmetered network. Empty is any time.";
          };
          minInterval = mkOption {
            type = types.strMatching goDuration;
            default = "24h";
            example = "168h";
            description = ''
              The least time between two runs, as a Go duration, which has no
              unit longer than `h`. Android decides when after that. Less than
              ${toString ((wire.values wire.agent.jobLimits).MinJobIntervalSeconds / 60)} minutes counts as that.
            '';
          };
          maxRuntime = mkOption {
            type = types.strMatching goDuration;
            default = "1h";
            example = "3h";
            description = "How long the unit may run, as a Go duration above zero: the agent stops it then, and the job counts as failed.";
          };
        };
      }));
    };

    hostFolders.mountPoint = mkOption {
      type = types.nullOr types.str;
      default = null;
      example = "/mnt/android";
      description = ''
        Where the Android folders shared in the app's settings are mounted,
        each in a directory of its name: absolute, or relative to the user's
        home. Null is `~/Android`. Only the user can enter the mounts (not
        even root), and they fail with EIO while the app is away.
      '';
    };

    gui = {
      enable = mkEnableOption ''
        the guest's Wayland apps as Android windows: the pocketnix compositor
        as a socket-activated user service with `WAYLAND_DISPLAY` set for the
        user's session, and by default PipeWire (the user in `audio`) with
        an "Android" output the app plays, xdg-desktop-portal (and with it the FileChooser integration) without
        its location and wallpaper portals, an icon theme read by librsvg, a
        basic font set, and wl-clipboard with the Wayland clipboard bridged to
        Android's while the compositor runs;
        CJK fonts need `fonts.enableDefaultPackages` or your own
      '';
      backends = mkOption {
        type = types.nonEmptyListOf (types.enum ["wayland" "video"]);
        default = ["wayland"];
        description = ''
          The GUI backends to install. `wayland` shows each guest app as an
          Android window through the pocketnix compositor. `video` shows the
          whole desktop as one H.264 stream, from a headless compositor on a
          Wayland socket of its own, which starts when the desktop is opened in
          the app. Its touch goes through `pocketnix-touch`, a sandboxed
          system service that alone may open `/dev/uinput` (by a group of its own,
          which no user is in): it holds one touchscreen, with touch capabilities
          only, and takes contacts from the session user alone, so that user
          can touch the desktop but can't create input devices of its own.
          Nothing depends on group membership, so a switch that adds `video`
          gives touch at once. The agent advertises what's installed, and the
          app's `gui.backend` setting picks among those.
        '';
      };
      package = mkOption {
        type = types.package;
        # As `package`, where this flake has a build for the system; else it's
        # built with this nixpkgs (cross-compiling, or a system the flake lacks).
        default =
          if pkgs.stdenv.buildPlatform == pkgs.stdenv.hostPlatform && self.packages.${pkgs.stdenv.hostPlatform.system} or {} ? pocketnix-compositor
          then self.packages.${pkgs.stdenv.hostPlatform.system}.pocketnix-compositor
          else pkgs.callPackage ./compositor.nix {};
        defaultText = lib.literalMD "this flake's `pocketnix-compositor` for the system where it has one, else `nix/compositor.nix` built with this nixpkgs";
        description = "The package providing `pocketnix-compositor`.";
      };
      perWindowVideo = mkOption {
        type = types.bool;
        default = false;
        description = ''
          Lets the compositor send a busy window as H.264 to an app that offers
          to decode it (the app's `gui.videoEncoding` setting), rather than as
          pixels. It runs `gui.video.package`'s `pocketnix-video-encoder` per
          such window. Off by default: that package links x264, so it is GPL
          and isn't in the pocketnix cache.
        '';
      };
      video = {
        package = mkOption {
          type = types.package;
          # As `gui.package`.
          default =
            if pkgs.stdenv.buildPlatform == pkgs.stdenv.hostPlatform && self.packages.${pkgs.stdenv.hostPlatform.system} or {} ? pocketnix-video
            then self.packages.${pkgs.stdenv.hostPlatform.system}.pocketnix-video
            else pkgs.callPackage ./video.nix {};
          defaultText = lib.literalMD "this flake's `pocketnix-video` for the system where it has one, else `nix/video.nix` built with this nixpkgs";
          description = "The package providing the video bridge, `pocketnix-video`, and `pocketnix-video-encoder`.";
        };
        swayConfig = mkOption {
          type = types.path;
          default = "${pkgs.callPackage ./video-desktop.nix {}}/etc/sway/config";
          defaultText = lib.literalMD "a terminal, and a bar a finger can use to open the guest's apps (`nix/video-desktop.nix`)";
          description = "The sway config of the `video` backend's desktop. The output's mode and scale are the app's, so it sets neither.";
        };
      };
      defaults = appSettings false;
      appDefaults = mkOption {
        default = {};
        example = {"org.gnome.Calculator".size = "compact";};
        description = "Window settings by desktop file id without `.desktop` (the app list's entry id; a window with no entry goes by its Wayland app id), over `gui.defaults`. Changes made in the app override both.";
        type = types.attrsOf (types.submodule {options = appSettings true;});
      };
    };

    gpu.enable = mkEnableOption ''
      the phone's GPU for the guest's Vulkan apps (experimental): from the
      VM's next start the app gives it a gfxstream GPU, and starts it without
      one where the phone's AVF can't. It installs Mesa's drivers, presents
      Vulkan windows through shared memory (the compositor takes no dmabufs)
      and, with the AVF kernel, loads `vgpu_relinquish`, without which Pixel
      hosts that never unmap a guest page (android14-6.1) map GPU memory
      only once per boot. OpenGL stays software rendered. Every guest user
      that can open the render node reaches the phone's gfxstream decoder
      and GPU driver, which parse its command streams outside the VM
    '';

    avf.enable = mkOption {
      type = types.bool;
      default = true;
      description = "The AVF platform: kernel, disk image, boot loader, first boot and the hvc0 console. Off for other hypervisors, such as NixOS tests.";
    };
    # Off only in the evaluation that yields the unwrapped installer.
    avf.wrapBootLoader = mkOption {
      type = types.bool;
      default = true;
      internal = true;
      visible = false;
    };
  };

  options.system.build.pocketnixImage = mkOption {
    type = types.attrsOf types.package;
    readOnly = true;
    description = "Raw GPT disk image for the pocketnix app, keyed by the system that assembles it.";
  };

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
      xdg.portal.extraPortals = [portalPackage];
      xdg.portal.config.common."org.freedesktop.impl.portal.FileChooser" = mkDefault "pocketnix";
      # xdg-desktop-portal 1.22 is Requisite on graphical-session.target (a drop-in does not clear it),
      # which only a unit that binds to it can start; this is nixos-fake-graphical-session's recipe.
      systemd.user.targets.pocketnix-graphical-session = {
        description = "Graphical session for xdg-desktop-portal";
        bindsTo = ["graphical-session.target"];
        wantedBy = ["default.target"];
      };
      systemd.user.services.pocketnix-portal = {
        description = "pocketnix FileChooser portal";
        serviceConfig = {
          Type = "dbus";
          BusName = portalBusName;
          ExecStart = "${lib.getExe' cfg.package "pocketnix-guest"} portal";
        };
      };
    })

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

    (mkIf cfg.avf.enable {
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
    })

    (mkIf mgd.enable (let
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
    }))

    {
      # Tabs get no login session, so only lingering starts the user manager
      # and with it the session bus (/run/user/<uid>/bus) they and notifyd use.
      users.users.${cfg.user}.linger = mkDefault true;
    }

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
      relinquish = lib.optional (kernelPackages.kernel ? kernelSource) (kernelPackages.callPackage ./vgpu-relinquish/package.nix {});
    in {
      hardware.graphics.enable = true;
      boot.extraModulePackages = relinquish;
      boot.kernelModules = lib.optional (relinquish != []) "vgpu_relinquish";
    }))

    (mkIf cfg.integrations.xdgOpen {
      environment.systemPackages = [openDesktop];
      xdg.mime.defaultApplications = lib.genAttrs openTypes (_: mkDefault "pocketnix-open.desktop");
    })
  ]);
}
