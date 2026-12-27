{
  description = "pocketnix: NixOS as a real host on Android, under AVF (pKVM)";

  # CI's builds: the aarch64 agent, compositor and kernel. templates/default/flake.nix has a copy,
  # since Nix ignores an input's nixConfig. checks.wire holds both to nix/wire.nix's release.cache.
  nixConfig = {
    extra-substituters = ["https://pocketnix.cachix.org"];
    extra-trusted-public-keys = ["pocketnix.cachix.org-1:KklXzNwjpGzopowh99lwsL3IeaidLtH+Fw7wniLw9Nw="];
  };

  inputs.nixpkgs.url = "github:nixos/nixpkgs/nixos-26.11";
  # Only checks.remote-hm evaluates it: homeManagerModules.remote takes the consumer's.
  inputs.home-manager = {
    url = "github:nix-community/home-manager/release-26.11";
    inputs.nixpkgs.follows = "nixpkgs";
  };

  # Not flakes, so a guest locking this flake needn't fetch them: only the app's and checks.ghostty-fuzz's builds use them.
  # ghostty's own pin of zig-overlay, for the Zig it asks for.
  inputs.zig-overlay = {
    url = "github:mitchellh/zig-overlay/2a2e6c1d56de3dc40626c869df85388e7972b52a";
    flake = false;
  };
  inputs.ghostty = {
    url = "github:ghostty-org/ghostty/vt-1.1.0";
    flake = false;
  };
  # Only this flake's own x86_64 compositor builds use it (`craneFor`).
  inputs.crane = {
    url = "github:ipetkov/crane/v0.24.0";
    flake = false;
  };

  outputs = {
    self,
    nixpkgs,
    home-manager,
    zig-overlay,
    ghostty,
    crane,
  }: let
    systems = ["aarch64-linux" "x86_64-linux"];
    forAll = f: nixpkgs.lib.genAttrs systems (system: f nixpkgs.legacyPackages.${system});
    # The Android SDK is unfree, and androidenv has it for x86_64 only.
    androidPkgs = import nixpkgs {
      system = "x86_64-linux";
      config = {
        allowUnfree = true;
        android_sdk.accept_license = true;
      };
    };
    qemuAndroid = import ./nix/qemu-android {inherit nixpkgs;};
    thirdParty = import ./nix/third-party {inherit nixpkgs qemuAndroid;};
    # nix/compositor.nix's `craneLib`, for x86_64's builds alone.
    craneFor = pkgs:
      if pkgs.stdenv.hostPlatform.system == "x86_64-linux"
      then import crane {inherit pkgs;}
      else null;
    # The checks that boot a guest, in the groups CI runs side by side (nix/check.nix). Every other check is "cheap".
    guestChecks = {
      vm-a = ["agent" "managed-boot" "recovery" "remote-hm" "sandbox"];
      vm-b = ["gui" "remote" "task-move" "video"];
      # Built of the guest's aarch64 closure, which x86_64 takes from the cache.
      image = ["avf-boot" "base-boot" "qemu-engine"];
    };
    ghosttyFor = pkgs:
      import ./nix/ghostty.nix {
        inherit pkgs nixpkgs zig-overlay;
        src = ghostty;
      };
  in {
    packages = forAll (pkgs: let
      own = self.packages.${pkgs.stdenv.hostPlatform.system};
    in
      {
        # The guest's agent and pocketnix-guest.
        pocketnix = pkgs.callPackage ./nix/go.nix {};
        # A remote's agent and pocketnix-guest, without eBPF, FUSE or D-Bus.
        pocketnix-remote = pkgs.callPackage ./nix/go.nix {
          pname = "pocketnix-remote";
          tags = ["remote"];
        };
        # `pocketnix.guest.sandbox`.
        pocketnix-sandbox = pkgs.callPackage ./nix/go.nix (import ./nix/sandbox-package.nix);
        pocketnix-cli = pkgs.callPackage ./nix/cli.nix {};
        default = own.pocketnix-cli;
        # On aarch64 it's the guest's gui.package; from x86_64 it builds under binfmt (slow).
        pocketnix-compositor = pkgs.callPackage ./nix/compositor.nix {craneLib = craneFor pkgs;};
        pocketnix-video = pkgs.callPackage ./nix/video.nix {};
        # The example guest's disk image, assembled by this system's tools.
        example-image = self.nixosConfigurations.example.config.system.build.pocketnixImage.${pkgs.stdenv.hostPlatform.system};
        # What the app downloads on first run: a managed guest the app hasn't configured yet.
        base-image = self.nixosConfigurations.base.config.system.build.pocketnixImage.${pkgs.stdenv.hostPlatform.system};
        options-doc = import ./nix/options-doc.nix {inherit pkgs nixpkgs self;};
        # The files nix/wire.nix renders, at their paths in the repo.
        wire = import ./nix/wire-gen.nix {inherit pkgs;};
      }
      // nixpkgs.lib.optionalAttrs (pkgs.stdenv.hostPlatform.system == "x86_64-linux") {
        # `pocketnix deploy agent`'s default: a static aarch64 agent in seconds, not minutes under binfmt.
        pocketnix-cross-aarch64 = pkgs.pkgsCross.aarch64-multiplatform.callPackage ./nix/go.nix {
          subPackages = ["cmd/pocketnix-agent"];
        };
        # `pocketnix deploy compositor`'s default. It links cross libraries the guest lacks:
        # deploy rewrites it to the guest's own (nix/deploy-rewrite.nix).
        pocketnix-compositor-cross-aarch64 = pkgs.pkgsCross.aarch64-multiplatform.callPackage ./nix/compositor.nix {};
        # The QEMU engine's executables, for arm64 Android. The APK carries `qemu-android-jnilibs`'
        # `jniLibs/`, and CI pushes it, with its licences, after `qemu-android-source`.
        qemu-android = qemuAndroid.qemu;
        vhost-device-vsock-android = qemuAndroid.vhost-device-vsock;
        qemu-android-jnilibs = thirdParty.jniLibs;
        # What publishing those owes (nix/third-party): the app's notices, and the release's source archive.
        qemu-android-notices = thirdParty.notices;
        qemu-android-source = thirdParty.tarball;
      }
      // nixpkgs.lib.optionalAttrs (pkgs.stdenv.hostPlatform.system == "aarch64-linux") {
        avf-kernel = pkgs.callPackage ./nix/avf-kernel/package.nix {};
        # gpu.enable's kernel module, for the AVF kernel.
        vgpu-relinquish = (pkgs.linuxPackagesFor own.avf-kernel).callPackage ./nix/vgpu-relinquish/package.nix {};
      });

    apps =
      nixpkgs.lib.recursiveUpdate (forAll (pkgs: let
        own = self.packages.${pkgs.stdenv.hostPlatform.system};
      in {
        provision = {
          type = "app";
          program = "${pkgs.writeShellScript "provision" ''exec ${own.pocketnix-cli}/bin/pocketnix provision "$@"''}";
          meta.description = "Install the app on a phone over adb and push a guest's disk image";
        };
        boot-example = {
          type = "app";
          program = "${pkgs.callPackage ./nix/qemu-boot.nix {image = own.example-image;}}/bin/boot-example";
          meta.description = "Boot the example guest's disk image under qemu-system-aarch64";
        };
        dev-agent = {
          type = "app";
          program = nixpkgs.lib.getExe (import ./nix/dev-agent.nix {inherit pkgs self;});
          meta.description = "Run the example guest's agent on this machine for the app on the Android emulator";
        };
        remote-agent = {
          type = "app";
          program = nixpkgs.lib.getExe (import ./nix/remote-agent.nix {inherit pkgs self;});
          meta.description = "Run the agent and compositor on this machine in the foreground, as a remote for the app to reach over ssh";
        };
        # The app's package search: pocketnix's nixpkgs for aarch64-linux, gzipped
        # lines of attribute, version and description (PackageIndex reads them).
        package-index = {
          type = "app";
          program = nixpkgs.lib.getExe (pkgs.writeShellApplication {
            name = "package-index";
            runtimeInputs = [pkgs.nix pkgs.jq pkgs.gzip];
            text = ''
              # Only what installs on the guest: unfree, broken and x86-only packages fail
              # its evaluation, and aliases repeat the attributes they name.
              nix-env -f ${nixpkgs} -qaP --json --meta --arg config '{ allowAliases = false; }' --argstr system aarch64-linux \
                | jq -r 'to_entries[] | select(.value.meta.available != false)
                    | [.key, (.value.version // ""), (.value.meta.description // "")] | @tsv' \
                | gzip -9 > "$1"
            '';
          });
          meta.description = "Write the app's package index to the file named";
        };
        options-doc = {
          type = "app";
          program = nixpkgs.lib.getExe (pkgs.writeShellApplication {
            name = "options-doc";
            runtimeInputs = [pkgs.git pkgs.coreutils];
            text = ''install -m 0644 ${own.options-doc} "$(git rev-parse --show-toplevel)/docs/options.md"'';
          });
          meta.description = "Write docs/options.md from the modules' option descriptions";
        };
        wire = {
          type = "app";
          program = nixpkgs.lib.getExe (pkgs.writeShellApplication {
            name = "wire";
            runtimeInputs = [pkgs.git pkgs.coreutils];
            text = ''
              root=$(git rev-parse --show-toplevel)
              ${nixpkgs.lib.concatMapStrings (f: "install -D -m 0644 ${own.wire}/${f} \"$root/${f}\"\n") own.wire.files}
            '';
          });
          meta.description = "Write the files generated from nix/wire.nix";
        };
        # --local finds this system's compositor and pocketnix-gui-bench on PATH.
        check = {
          type = "app";
          program = nixpkgs.lib.getExe (import ./nix/check.nix {inherit pkgs guestChecks;});
          meta.description = "Build this system's checks, cheap ones first, and run the app's gradle line";
        };
        bench = {
          type = "app";
          program = "${pkgs.writeShellScript "bench" ''
            PATH=${own.pocketnix-compositor}/bin:$PATH
            exec ${own.pocketnix-cli}/bin/pocketnix bench "$@"
          ''}";
          meta.description = "Benchmark the GUI pipeline on a phone, or on the desktop with --local";
        };
      })) {
        x86_64-linux.gradle = {
          type = "app";
          program = nixpkgs.lib.getExe (import ./nix/gradle.nix {
            pkgs = androidPkgs;
            inherit (self.packages.x86_64-linux) pocketnix pocketnix-compositor;
            ghostty = ghosttyFor androidPkgs;
            inherit thirdParty;
          });
          meta.description = "Run ./gradlew with the Android SDK and the JVM tests' real agent, compositor and foot";
        };
      };

    # For a consumer's own nixpkgs (e.g. `pocketnix.guest.package = pkgs.pocketnix`); needs Go ≥ go.mod's.
    overlays.default = final: _prev: {
      pocketnix = final.callPackage ./nix/go.nix {};
      pocketnix-cli = final.callPackage ./nix/cli.nix {};
    };

    nixosModules.guest = import ./nix/module.nix {inherit self;};
    nixosModules.default = self.nixosModules.guest;
    # A guest the phone manages (`pocketnix.guest.managed`).
    nixosModules.managed = {
      imports = [self.nixosModules.guest];
      pocketnix.guest = {
        enable = true;
        managed.enable = true;
      };
    };

    # A managed guest's system, as its own flake (nix/managed/flake.nix) builds it:
    # `selections` is the app's pocketnix.json.
    lib.managedSystem = {
      selections,
      modules ? [],
    }:
      nixpkgs.lib.nixosSystem {
        modules =
          [
            self.nixosModules.managed
            {
              nixpkgs.hostPlatform = "aarch64-linux";
              pocketnix.guest.managed.selections = selections;
            }
          ]
          ++ modules;
      };
    # For the desktop the guests update from (`pocketnix.guest.updates.buildHost`).
    nixosModules.buildHost = ./nix/build-host.nix;
    # A machine the app reaches over ssh.
    nixosModules.remote = import ./nix/remote.nix {inherit self;};
    # The same, for a home-manager user.
    homeManagerModules.remote = import ./nix/remote-hm.nix {inherit self;};

    templates.default = {
      path = ./templates/default;
      description = "A pocketnix guest";
      welcomeText = ''
        A pocketnix guest, `nixosConfigurations.phone`. Rename the user and
        the host in `configuration.nix`, then follow docs/getting-started.md
        at https://github.com/nickolaj-jepsen/pocketnix.
      '';
    };

    nixosConfigurations.base = self.lib.managedSystem {
      selections = {};
      modules = [./nix/managed/configuration.nix];
    };

    nixosConfigurations.example = nixpkgs.lib.nixosSystem {
      modules = [
        self.nixosModules.default
        ./example/configuration.nix
        {nixpkgs.hostPlatform = "aarch64-linux";}
      ];
    };

    checks =
      nixpkgs.lib.recursiveUpdate
      (forAll (pkgs: let
        own = self.packages.${pkgs.stdenv.hostPlatform.system};
      in {
        go = pkgs.callPackage ./nix/go.nix {withTests = true;};
        go-remote = pkgs.callPackage ./nix/go.nix {
          pname = "pocketnix-remote";
          withTests = true;
          tags = ["remote"];
        };
        compositor = pkgs.callPackage ./nix/compositor.nix {
          craneLib = craneFor pkgs;
          withTests = true;
          withVideoTests = pkgs.stdenv.hostPlatform.isx86_64;
        };
        lint = import ./nix/lint.nix {inherit pkgs;};
        # bootsAGuest: `nix run .#check` refuses it, as it does a NixOS test, outside `guestChecks`.
        avf-boot =
          pkgs.callPackage ./nix/avf-boot-test.nix {
            name = "avf-boot";
            image = own.example-image;
            prompt = ''@[^ ]+:~\]\$'';
          }
          // {bootsAGuest = true;};
        format = (import ./nix/treefmt.nix {inherit pkgs;}).check self;
        module-deps = import ./nix/module-deps.nix {inherit pkgs;};
        provenance = import ./nix/provenance.nix {inherit pkgs;};
        remote-config = import ./nix/remote-config-check.nix {inherit pkgs self nixpkgs;};
        options-doc = pkgs.runCommand "pocketnix-options-doc-check" {} ''
          diff -u ${./docs/options.md} ${own.options-doc} || { echo "docs/options.md is stale: nix run .#options-doc" >&2; exit 1; }
          touch $out
        '';
        wire = pkgs.runCommand "pocketnix-wire-check" {} ''
          stale=
          ${nixpkgs.lib.concatMapStrings (f: let
            committed = ./. + "/${f}";
          in
            if builtins.pathExists committed
            then "diff -u ${committed} ${own.wire}/${f} || stale=1\n"
            else "echo 'missing: ${f}' >&2; stale=1\n")
          own.wire.files}
          [ -z "$stale" ] || { echo "generated files are stale: nix run .#wire" >&2; exit 1; }
          # docs/gui-protocol.md is the wire spec: its frame types are nix/wire.nix's.
          sed -n '/^### Frame types/,/^##* /{/^| `0x/p}' ${./docs/gui-protocol.md} | grep -v '(reserved)' > doc-rows
          diff -u --label 'docs/gui-protocol.md "Frame types"' doc-rows \
            --label nix/wire.nix ${pkgs.writeText "gui-frame-rows" own.wire.guiFrameRows} \
            || { echo 'docs/gui-protocol.md "Frame types" and nix/wire.nix'"'"'s gui.frames differ' >&2; exit 1; }
          # Built first: the copies of nix/wire.nix's release section that can't import it.
          : ${import ./nix/wire-release-check.nix {
            inherit pkgs guestChecks;
            moduleSettings = self.nixosConfigurations.base.config.nix.settings;
          }}
          touch $out
        '';
        # Evaluates a managed guest's seed flake against this checkout, the way
        # the app configures one, and checks that its switches reach the system:
        # its drv path. nix/managed has no pocketnix.json (the seed writes the
        # module's selections), so its readFile gets these.
        managed = let
          selections = {
            user = "alice";
            services = {
              ssh = true;
              gui = true;
            };
          };
          flake =
            scopedImport {
              builtins =
                builtins
                // {
                  readFile = p:
                    if baseNameOf p == "pocketnix.json"
                    then builtins.toJSON selections
                    else builtins.readFile p;
                };
            }
            ./nix/managed/flake.nix;
          outputs = flake.outputs {pocketnix = self;};
          system = outputs.nixosConfigurations.pocketnix.config;
          guest = system.pocketnix.guest;
          reached = {
            "the user" = guest.user == selections.user;
            "ssh's forward" = guest.forwards ? ssh;
            "Desktop apps" = guest.gui.enable;
            "Desktop apps' clipboard bridge" = system.systemd.user.services ? pocketnix-clipboard;
            "Desktop apps' Android sound output" = system.services.pipewire.extraConfig.pipewire ? pocketnix-audio;
          };
          missing = builtins.attrNames (nixpkgs.lib.filterAttrs (_: ok: !ok) reached);
        in
          assert nixpkgs.lib.assertMsg (missing == []) "a managed guest's selections don't reach the system: ${nixpkgs.lib.concatStringsSep ", " missing}";
            pkgs.writeText "pocketnix-managed" (builtins.unsafeDiscardStringContext system.system.build.toplevel.drvPath);
        # What the module makes of names nix/wire.nix's patterns also judge elsewhere: the
        # same names are in the agent's TestManagedSelectionsUserNames and TestJobNames, and
        # the app's SelectionsTest and TerminalThemeTest.
        wire-patterns = let
          inherit (nixpkgs) lib;
          example = self.nixosConfigurations.example;
          userType = example.options.pocketnix.guest.managed.selections.user.type;
          wrongNames =
            builtins.filter (n: !userType.check n) ["" "alice" "_svc" "a-b_1" "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"]
            ++ builtins.filter userType.check ["aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa" "Alice" "1abc" "-x" "a b" "al.ice" "alice\n"];
          messages = guest:
            lib.concatMap (a: lib.optional (!a.assertion) a.message)
            (example.extendModules {modules = [{pocketnix.guest = guest;}];}).config.assertions;
          # The words of what a guest with these theme keys fails on, which name the keys it refuses.
          refusals = keys: lib.concatMap (lib.splitString " ") (messages {terminal.theme.colors = lib.genAttrs keys (_: "#000000");});
          jobRefused = name: messages {jobs.${name}.unit = "backup.service";} != [];
          wrongJobs = builtins.filter jobRefused ["backup" "Back-up_2" "-x"] ++ builtins.filter (n: !jobRefused n) ["" "a b" "a.b" "backup\n" "bäckup"];
          unitType = (example.options.pocketnix.guest.jobs.type.getSubOptions []).unit.type;
          wrongUnits =
            builtins.filter (u: !unitType.check u) ["backup.service" "backup@home.service" "a:b_c-d.e\\x2d1.service"]
            ++ builtins.filter unitType.check ["" ".service" "--force" "*.service" "a?.service" "/a.service" "a b.service" "a.service b.service" "backup.service\n" "backup.timer" "backup"];
          timeless = builtins.filter (d: messages {jobs.backup.maxRuntime = d;} == []) ["0" "0s" "0h0.0m"] ++ builtins.filter (d: messages {jobs.backup.maxRuntime = d;} != []) ["1s" "0.5h" "0h10m"];
          badKeys = ["color256" "color300" "color1000" "color01" "color" "color-1" "cursor2" "Foreground" "COLOR1" "foregroundbackground" "foreground\n" "color٣"];
          goodRefused = refusals ["foreground" "background" "cursor" "color0" "color9" "color10" "color99" "color100" "color199" "color200" "color249" "color250" "color255"];
          badTaken = lib.subtractLists (refusals badKeys) badKeys;
        in
          assert lib.assertMsg (wrongNames == []) "pocketnix.guest.managed.selections.user misjudges: ${builtins.toJSON wrongNames}";
          assert lib.assertMsg (goodRefused == [] && badTaken == []) "pocketnix.guest.terminal.theme.colors misjudges: refused ${builtins.toJSON goodRefused}, took ${builtins.toJSON badTaken}";
          assert lib.assertMsg (wrongJobs == [] && wrongUnits == [] && timeless == []) "pocketnix.guest.jobs misjudges: names ${builtins.toJSON wrongJobs}, units ${builtins.toJSON wrongUnits}, maxRuntime ${builtins.toJSON timeless}";
            pkgs.writeText "pocketnix-wire-patterns" "";
        # Evaluates the template against this checkout without building it: its systems' drv paths.
        template = let
          template = (import ./templates/default/flake.nix).outputs {
            inherit nixpkgs;
            pocketnix = self;
          };
        in
          pkgs.writeText "pocketnix-template" (builtins.unsafeDiscardStringContext (toString (
            map (c: c.config.system.build.toplevel.drvPath) (builtins.attrValues template.nixosConfigurations)
          )));
      }))
      {
        # A managed guest with every switch on: CI's build puts all it needs in
        # the cache, so a phone's rebuild only downloads.
        aarch64-linux.managed-all =
          (self.lib.managedSystem {
            selections = {
              user = "user";
              services = nixpkgs.lib.mapAttrs (_: _: true) self.nixosConfigurations.base.options.pocketnix.guest.managed.selections.services;
            };
            modules = [./nix/managed/configuration.nix];
          }).config.system.build.toplevel;
        # The base image's system is what every managed guest downloads and keeps:
        # it fails past a budget, so growing it is a choice made here.
        aarch64-linux.base-closure = let
          pkgs = nixpkgs.legacyPackages.aarch64-linux;
          budgetMiB = 1200;
          info = pkgs.closureInfo {rootPaths = [self.nixosConfigurations.base.config.system.build.toplevel];};
        in
          pkgs.runCommand "pocketnix-base-closure" {} ''
            size=$(cat ${info}/total-nar-size)
            echo "the base system's closure: $((size >> 20)) MiB of ${toString budgetMiB}"
            if [ "$size" -gt $((${toString budgetMiB} << 20)) ]; then
              echo "over budget: shrink the closure, or raise budgetMiB in flake.nix" >&2
              exit 1
            fi
            echo "$size" > $out
          '';
        # The base image as users download it, assembled on aarch64 as a release's is.
        # Under binfmt that assembly fails (`imageBuiltOn`): it needs an aarch64 builder.
        aarch64-linux.base-boot =
          nixpkgs.legacyPackages.aarch64-linux.callPackage ./nix/avf-boot-test.nix {
            name = "base-boot";
            image = self.packages.aarch64-linux.base-image;
            # Its autologin is root.
            prompt = ''@[^ ]+:~\][$#]'';
          }
          // {bootsAGuest = true;};
        # Not on aarch64, whose CI job pushes what it builds: this links the GPL x264, and a push
        # would publish it with no source beside it.
        x86_64-linux.video-unit = nixpkgs.legacyPackages.x86_64-linux.callPackage ./nix/video.nix {withTests = true;};
        x86_64-linux.third-party = thirdParty.check self.devShells.x86_64-linux.default;
        # x86_64 only: CI's aarch64 job pushes what it builds, and this builds edk2 from QEMU's tree,
        # which a push would publish without its licences' notices.
        x86_64-linux.qemu-engine =
          nixpkgs.legacyPackages.x86_64-linux.callPackage ./nix/qemu-engine-test.nix {
            image = self.packages.x86_64-linux.example-image;
          }
          // {bootsAGuest = true;};
        # x86_64 only, as qemu-engine: a push from CI's aarch64 job would publish the library's build without its notices.
        x86_64-linux.ghostty-fuzz = import ./nix/ghostty-fuzz.nix {
          pkgs = nixpkgs.legacyPackages.x86_64-linux;
          ghostty = ghosttyFor nixpkgs.legacyPackages.x86_64-linux;
        };
        x86_64-linux.agent = import ./nix/test.nix {
          inherit self;
          pkgs = nixpkgs.legacyPackages.x86_64-linux;
        };
        x86_64-linux.managed-boot = import ./nix/managed-test.nix {
          inherit self;
          pkgs = nixpkgs.legacyPackages.x86_64-linux;
        };
        # docs/recovery.md's recipe, run on two disposable guests.
        x86_64-linux.recovery = import ./nix/recovery-test.nix {
          inherit self;
          pkgs = nixpkgs.legacyPackages.x86_64-linux;
        };
        # scripts/task-move.sh between two machines without pocketnix.
        x86_64-linux.task-move = import ./nix/task-move-test.nix {pkgs = nixpkgs.legacyPackages.x86_64-linux;};
        x86_64-linux.gui = import ./nix/gui-test.nix {
          inherit self;
          pkgs = nixpkgs.legacyPackages.x86_64-linux;
        };
        x86_64-linux.video = import ./nix/video-test.nix {
          inherit self;
          pkgs = nixpkgs.legacyPackages.x86_64-linux;
        };
        x86_64-linux.remote = import ./nix/remote-test.nix {
          inherit self;
          pkgs = nixpkgs.legacyPackages.x86_64-linux;
        };
        x86_64-linux.remote-hm = import ./nix/remote-hm-test.nix {
          inherit self home-manager;
          pkgs = nixpkgs.legacyPackages.x86_64-linux;
        };
        x86_64-linux.sandbox = import ./nix/sandbox-test.nix {
          inherit self;
          pkgs = nixpkgs.legacyPackages.x86_64-linux;
        };
        # CI's build puts it in the cache: a managed guest that turns the sandbox on compiles nothing.
        aarch64-linux.sandbox-package = self.packages.aarch64-linux.pocketnix-sandbox;
        aarch64-linux.vgpu-relinquish = self.packages.aarch64-linux.vgpu-relinquish;
      };

    # `nix develop`, then `./gradlew assembleDebug`.
    devShells.x86_64-linux.default = import ./nix/devshell.nix {
      pkgs = androidPkgs;
      ghostty = ghosttyFor androidPkgs;
      inherit thirdParty;
    };

    formatter = forAll (pkgs: import ./nix/treefmt.nix {inherit pkgs;});
  };
}
