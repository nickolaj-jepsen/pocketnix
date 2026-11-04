# By default without tests/, so editing them doesn't rebuild a GUI guest's
# image; `withTests` runs them.
{
  lib,
  rustPlatform,
  pkg-config,
  libxkbcommon,
  foot,
  makeFontsConf,
  dejavu_fonts,
  callPackage,
  ffmpeg-headless,
  withTests ? false,
  # per_window_video's encoder and decoder. Off where CI pushes what it builds, as a
  # push would publish the GPL encoder and ffmpeg with no source beside them.
  withVideoTests ? false,
}:
rustPlatform.buildRustPackage ({
    pname = "pocketnix-compositor";
    version = lib.fileContents ../VERSION;
    src = lib.fileset.toSource {
      root = ../compositor;
      fileset =
        if withTests
        then ../compositor
        else lib.fileset.difference ../compositor ../compositor/tests;
    };
    cargoLock.lockFile = ../compositor/Cargo.lock;

    nativeBuildInputs = [pkg-config];
    buildInputs = [libxkbcommon];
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
    # Each test starts its own compositor; one at a time keeps their logs apart.
    checkFlags = ["--test-threads=1"];
  }
  // lib.optionalAttrs (withTests && withVideoTests) {
    POCKETNIX_VIDEO_ENCODER = lib.getExe' (callPackage ./video.nix {}) "pocketnix-video-encoder";
    FFMPEG = lib.getExe' ffmpeg-headless "ffmpeg";
    FFPROBE = lib.getExe' ffmpeg-headless "ffprobe";
  })
