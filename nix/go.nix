# One Go module, built per use: by default the guest's binaries, from a
# source without the tests or the other commands, so neither rebuilds the
# guest's image; `withTests` vets and tests the whole module instead. `tags`
# are Go build tags: "remote" builds a remote's agent, without eBPF, FUSE or D-Bus.
{
  lib,
  stdenv,
  buildGoModule,
  llvmPackages,
  e2fsprogs,
  dbus,
  gitMinimal,
  go-tools,
  pname ? "pocketnix",
  subPackages ? ["cmd/pocketnix-agent" "cmd/pocketnix-guest"],
  withTests ? false,
  tags ? [],
}: let
  # bpf2go's output is only compiled by a build that imports internal/portwatch; `go vet ./...` does.
  needsBPF = withTests || tags == [];
  otherCommands = lib.filter (c: !lib.elem "cmd/${c}" subPackages) (lib.attrNames (builtins.readDir ../go/cmd));
in
  buildGoModule (finalAttrs:
    {
      inherit pname tags;
      # The app shares it; a git rev here would rebuild the agent, and so the image, on every commit.
      version = lib.fileContents ../VERSION;
      src = lib.fileset.toSource {
        root = ../go;
        fileset =
          if withTests
          then ../go
          else
            lib.fileset.difference ../go (lib.fileset.unions (
              [(lib.fileset.fileFilter (f: lib.hasSuffix "_test.go" f.name) ../go)]
              ++ map (c: ../go/cmd + "/${c}") otherCommands
            ));
      };
      subPackages = lib.optionals (!withTests) subPackages;
      # A module cache rather than vendor/, whose contents follow the source's imports: every
      # variant shares this hash.
      proxyVendor = true;
      vendorHash = "sha256-4lP2HSoobu81vk4kTDxnmDNyiBy1KvIbNl9YBhSBOBI=";

      # The agent runs in the guest from a NixOS store path; no cgo keeps it a single static binary.
      # Test builds enable cgo so `go test -race` runs.
      env =
        {
          CGO_ENABLED =
            if withTests
            then 1
            else 0;
        }
        # nixpkgs' cross Go links externally through the cross gcc, which breaks bpf2go's host build.
        # In env, not preBuild: there the agent still links dynamically against the cross glibc.
        // lib.optionalAttrs (stdenv.buildPlatform != stdenv.hostPlatform) {GO_EXTLINK_ENABLED = "0";};
      # bpf2go's clang and llvm-strip. Unwrapped: the wrapper's hardening flags aren't valid for BPF,
      # and its cross-compiling name is target-prefixed.
      nativeBuildInputs = lib.optionals needsBPF [llvmPackages.clang-unwrapped llvmPackages.llvm];
      # The BPF object is git-ignored; GOOS/GOARCH cleared so the generator runs on the build platform.
      preBuild = lib.optionalString needsBPF "GOOS= GOARCH= go generate ./internal/portwatch";
      doCheck = withTests;
      # The --inject tests edit a real ext4 image; notifyd's run a private session bus; the sandbox's
      # apply patches; go-tools supplies staticcheck.
      nativeCheckInputs = [e2fsprogs dbus gitMinimal go-tools];
      preCheck = ''
        export XDG_CACHE_HOME=$TMPDIR/.cache
        go vet ${lib.optionalString (tags != []) "-tags ${lib.concatStringsSep "," tags} "}./...
        staticcheck -checks=inherit,-ST1005${lib.optionalString (tags != []) ",-U1000"} ${lib.optionalString (tags != []) "-tags ${lib.concatStringsSep "," tags} "}./...
      '';
      # The shell hooks ride with the agent, so a remote with only the package can source them.
      # The tags' part stops the build if a dependency they leave out comes back.
      postInstall =
        lib.optionalString (!withTests) ''
          install -Dm644 -t $out/share/pocketnix/shell-integration ${./shell-integration}/pocketnix.{bash,zsh,fish}
        ''
        + lib.optionalString (tags != [] && !withTests) ''
          for bin in $out/bin/*; do
            if go version -m "$bin" | grep -E 'cilium/ebpf|hanwen/go-fuse|godbus/dbus'; then
              echo "$bin links what the tags ${toString tags} leave out" >&2
              exit 1
            fi
          done
        '';
      ldflags = [
        "-s"
        "-X main.version=${finalAttrs.version}"
      ];

      meta = {
        description = "pocketnix guest agent and host-side CLI";
        license = lib.licenses.gpl3Plus;
        mainProgram = baseNameOf (lib.head subPackages);
        platforms = lib.platforms.linux;
      };
    }
    # Only the tests' variant: the guest's binaries keep their derivation.
    // lib.optionalAttrs withTests {
      # One `go test` for the module: buildGoModule's own runs one package after another, and the
      # slowest package alone takes most of the wall time.
      checkPhase = ''
        runHook preCheck
        export GOFLAGS=''${GOFLAGS//-trimpath/}
        # The CLI tests' fake adb, without the race detector (fakeBinaryEnv).
        export POCKETNIX_TEST_FAKE_BINARY=$TMPDIR/pocketnix-test-fake
        go test -vet=off -c ${lib.optionalString (tags != []) "-tags=${lib.concatStringsSep "," tags} "}-o "$POCKETNIX_TEST_FAKE_BINARY" ./cmd/pocketnix
        # Go's own limit is per package, and too short for the CLI's on a busy CI runner.
        GORACE=atexit_sleep_ms=0 go test -race -timeout 30m -vet=off -p $NIX_BUILD_CORES ${lib.optionalString (tags != []) "-tags=${lib.concatStringsSep "," tags} "}-ldflags="''${ldflags[*]}" ./...
        runHook postCheck
      '';
    })
