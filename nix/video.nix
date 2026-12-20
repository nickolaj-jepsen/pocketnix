# The video bridge (docs/video-protocol.md): x264 and libyuv behind a small C shim.
{
  lib,
  rustPlatform,
  pkg-config,
  libxkbcommon,
  libyuv,
  x264,
}:
rustPlatform.buildRustPackage {
  pname = "pocketnix-video";
  version = lib.fileContents ../VERSION;
  src = lib.fileset.toSource {
    root = ./..;
    fileset = lib.fileset.unions [
      ../video/Cargo.toml
      ../video/Cargo.lock
      ../video/build.rs
      ../video/src
      ../video/shim
      ../rust/pocketnix-common
    ];
  };
  cargoRoot = "video";
  buildAndTestSubdir = "video";
  cargoLock.lockFile = ../video/Cargo.lock;

  nativeBuildInputs = [pkg-config];
  buildInputs = [libxkbcommon libyuv x264];

  meta = {
    description = "pocketnix's video bridge: a headless desktop as an H.264 stream to the app";
    license = lib.licenses.gpl3Plus;
    mainProgram = "pocketnix-video";
    platforms = lib.platforms.linux;
  };
}
