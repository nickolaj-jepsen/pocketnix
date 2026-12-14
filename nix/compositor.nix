# By default without tests/, so editing them doesn't rebuild a GUI guest's
# image; `withTests` runs them.
{
  lib,
  rustPlatform,
  pkg-config,
  libxkbcommon,
  zstd,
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
      root = ../compositor;
      inherit fileset;
    };
  common =
    {
      pname = "pocketnix-compositor";
      version = lib.fileContents ../VERSION;
      src = source (
        if withTests
        then ../compositor
        else lib.fileset.difference ../compositor ../compositor/tests
      );

      nativeBuildInputs = [pkg-config];
      # zstd: nixpkgs' cargo setup hook sets ZSTD_SYS_USE_PKG_CONFIG, so under rustPlatform
      # zstd-sys links the system's library instead of building its own.
      buildInputs = [libxkbcommon zstd];
      doCheck = withTests;

      meta = {
        description = "pocketnix's guest Wayland compositor, serving windows to the app";
        license = lib.licenses.asl20;
        mainProgram = "pocketnix-compositor";
        platforms = lib.platforms.linux;
      };
    }
    // lib.optionalAttrs withTests {
      # tests/gui.rs runs foot against the compositor when FOOT is set.
      nativeCheckInputs = [foot];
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
      // {cargoLock.lockFile = ../compositor/Cargo.lock;}
      // lib.optionalAttrs withTests {checkFlags = [oneTestAtATime];})
  else
    craneLib.buildPackage (common
      // {
        # From the source with tests/ whether or not this build runs them, so both share it: crane
        # stubs the compositor's own code, and the dependencies change only with Cargo.lock.
        cargoArtifacts = craneLib.buildDepsOnly {
          inherit (common) pname version nativeBuildInputs buildInputs;
          src = source ../compositor;
        };
        cargoTestExtraArgs = "-- ${oneTestAtATime}";
      })
