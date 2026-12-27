# By default without tests/, so editing them doesn't rebuild a GUI guest's
# image; `withTests` runs them.
{
  lib,
  rustPlatform,
  pkg-config,
  libxkbcommon,
  zstd,
  clippy,
  foot,
  makeFontsConf,
  dejavu_fonts,
  callPackage,
  ffmpeg-headless,
  withTests ? false,
  # per_window_video's encoder and decoder. Off where CI pushes what it builds, as a
  # push would publish the GPL encoder and ffmpeg with no source beside them.
  withVideoTests ? false,
  # When given, crane builds the dependencies as a derivation of their own, which the package and
  # the tests share, so a change to the compositor rebuilds only it: they are four fifths of a
  # build. The flake passes it for x86_64 only; the guests' aarch64 build, the cross build and a
  # consumer's nixpkgs build with rustPlatform.
  craneLib ? null,
}: let
  source = fileset:
    lib.fileset.toSource {
      root = ./..;
      fileset = lib.fileset.unions [fileset ../rust/pocketnix-common];
    };
  # Whether or not the tests run.
  base = {
    pname = "pocketnix-compositor";
    version = lib.fileContents ../VERSION;

    nativeBuildInputs = [pkg-config];
    # zstd: nixpkgs' cargo setup hook sets ZSTD_SYS_USE_PKG_CONFIG, so under rustPlatform
    # zstd-sys links the system's library instead of building its own.
    buildInputs = [libxkbcommon zstd];

    meta = {
      description = "pocketnix's guest Wayland compositor, serving windows to the app";
      license = lib.licenses.asl20;
      mainProgram = "pocketnix-compositor";
      platforms = lib.platforms.linux;
    };
  };
  common =
    base
    // {
      src = source (
        if withTests
        then ../compositor
        else lib.fileset.difference ../compositor ../compositor/tests
      );
      doCheck = withTests;
    }
    // lib.optionalAttrs withTests {
      # tests/gui.rs runs foot against the compositor when FOOT is set.
      nativeCheckInputs = [clippy foot];
      FOOT = lib.getExe foot;
      FONTCONFIG_FILE = makeFontsConf {fontDirectories = [dejavu_fonts];};
    }
    // lib.optionalAttrs (withTests && withVideoTests) {
      POCKETNIX_VIDEO_ENCODER = lib.getExe' (callPackage ./video.nix {}) "pocketnix-video-encoder";
      FFMPEG = lib.getExe' ffmpeg-headless "ffmpeg";
      FFPROBE = lib.getExe' ffmpeg-headless "ffprobe";
    };
  # Each test starts its own compositor; one at a time keeps their logs apart.
  oneTestAtATime = "--test-threads=1";
in
  if craneLib == null
  then
    rustPlatform.buildRustPackage (common
      // {
        cargoRoot = "compositor";
        buildAndTestSubdir = "compositor";
        cargoLock.lockFile = ../compositor/Cargo.lock;
      }
      // lib.optionalAttrs withTests {
        # preCheck runs in the source root, before the hook enters buildAndTestSubdir.
        preCheck = "cargo clippy --release --offline --all-targets --manifest-path compositor/Cargo.toml -- -D warnings";
        checkFlags = [oneTestAtATime];
      })
  else let
    crane = {
      cargoToml = ../compositor/Cargo.toml;
      cargoLock = ../compositor/Cargo.lock;
      cargoVendorDir = craneLib.vendorCargoDeps {cargoLock = ../compositor/Cargo.lock;};
      cargoExtraArgs = "--manifest-path compositor/Cargo.toml";
      # Align cargo's target dir with crane's cargoArtifacts copy at $PWD/target.
      CARGO_TARGET_DIR = "target";
    };
  in
    craneLib.buildPackage (common
      // crane
      // {
        # Of `base`, and from the source with tests/, whether or not this build runs them, so both share
        # it, dev-dependencies and all: crane stubs the compositor's own code, and the dependencies change
        # only with Cargo.lock.
        cargoArtifacts = craneLib.buildDepsOnly (base
          // crane
          // {
            src = source ../compositor;
          });
        cargoTestExtraArgs = "-- ${oneTestAtATime}";
        checkPhaseCargoCommand = ''
          cargo clippy --release --offline --all-targets ${crane.cargoExtraArgs} -- -D warnings
          cargoWithProfile test ${crane.cargoExtraArgs} -- ${oneTestAtATime}
        '';
        # crane's installFromCargoBuildLog runs cargo metadata from $PWD (source/), not compositor/.
        doNotPostBuildInstallCargoBinaries = true;
        installPhaseCommand = ''
          install -Dm755 -t $out/bin target/release/pocketnix-compositor target/release/pocketnix-gui-bench
        '';
      })
