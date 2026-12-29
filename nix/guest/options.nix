# Module options for pocketnix.guest and system.build.pocketnixImage.
{self}: {
  config,
  lib,
  pkgs,
  ...
}: let
  cfg = config.pocketnix.guest;
  inherit (lib) mkOption mkEnableOption types;

  extraKey = types.submodule {
    options = {
      key = mkOption {
        type = types.str;
        description = "Termux extra-keys name (ESC, TAB, CTRL, ALT, UP, PGUP, F1, …) or a literal character.";
      };
      popup = mkOption {
        type = types.nullOr types.str;
        default = null;
        description = "Key that holding this one sends. In an app's window in Android's own list of recent apps, a swipe up from it does.";
      };
      label = mkOption {
        type = types.nullOr types.str;
        default = null;
        description = "Text shown on the button instead of the key's name.";
      };
    };
  };

  wire = import ../wire.nix;
  controlPort = toString (wire.values wire.agent.port).ControlPort;
  jobNames = wire.values wire.agent.jobNames;
  shared = import ../gui-units.nix {inherit lib pkgs;};
  inherit (shared) goDuration;
  upd = cfg.updates;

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
in {
  options.pocketnix.guest = {
    enable = mkEnableOption "the pocketnix guest side";
    package = mkOption {
      type = types.package;
      # This flake's build, whose nixpkgs has the Go that go.mod wants; when
      # cross-compiling, this nixpkgs' build, as Go cross-compiles natively.
      default =
        if pkgs.stdenv.buildPlatform == pkgs.stdenv.hostPlatform && self.packages ? ${pkgs.stdenv.hostPlatform.system}
        then self.packages.${pkgs.stdenv.hostPlatform.system}.pocketnix
        else pkgs.callPackage ../go.nix {};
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
        # The keys the bar always has are the app's `START` and `LAST`, copied.
        description = "Keys for the app's bar while you type, in Termux's extra-keys vocabulary, after the ones it always has: `ESC`, `CTRL`, `TAB`, `ARROWS` (the four arrow keys) and `ENTER`. An app's window in Android's own list of recent apps has these alone, a page for each row.";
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
          How many system generations to keep besides the running, the booted
          and the next to boot. After each boot and each switch from the app the
          agent deletes the rest and collects the store's garbage; null keeps every
          generation.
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

    host.colorScheme = mkOption {
      type = types.bool;
      default = config.xdg.portal.enable;
      defaultText = lib.literalExpression "config.xdg.portal.enable";
      description = ''
        Tell desktop apps to go light or dark with the phone, through
        xdg-desktop-portal's Settings, which GTK 4, libadwaita, Firefox and
        Chromium follow while they run. GTK 3 and Qt apps keep their own
        theme; KDE's follow with `QT_QPA_PLATFORMTHEME=gnome` in their
        environment. The user's own `color-scheme` in dconf counts only until
        the phone has said, or with this off. It starts
        `graphical-session.target` at login, as `integrations.portal` does.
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
        Where the Android folders shared on the host's page in the app are
        mounted, each in a directory of its name: absolute, or relative to
        the user's home. Null is `~/Android`. Only the user can enter the
        mounts (not even root), and they fail with EIO while the app is away.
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
          else pkgs.callPackage ../compositor.nix {};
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
            else pkgs.callPackage ../video.nix {};
          defaultText = lib.literalMD "this flake's `pocketnix-video` for the system where it has one, else `nix/video.nix` built with this nixpkgs";
          description = "The package providing the video bridge, `pocketnix-video`, and `pocketnix-video-encoder`.";
        };
        swayConfig = mkOption {
          type = types.path;
          default = "${pkgs.callPackage ../video-desktop.nix {}}/etc/sway/config";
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
}
