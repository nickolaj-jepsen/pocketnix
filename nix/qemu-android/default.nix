# qemu-system-aarch64 and vhost-device-vsock for arm64 Android, cross-built on x86_64 with the app's
# NDK, and `jniLibs`: both as Gradle wants them, <abi>/lib*.so. Android extracts only lib*.so from an
# APK, so that's how an executable reaches nativeLibraryDir.
{nixpkgs}: let
  pkgs = import ./pkgs.nix {inherit nixpkgs;};
  qemu = import ./qemu.nix {inherit pkgs;};
  vhost-device-vsock = pkgs.vhost-device-vsock.overrideAttrs {
    doCheck = false;
    outputs = ["out"];
    postInstall = "";
  };
  firmware = pkgs.buildPackages.callPackage ./firmware.nix {inherit (qemu) src;};
  readelf = "${pkgs.stdenv.cc.bintools.bintools}/bin/llvm-readelf";
in {
  inherit pkgs qemu vhost-device-vsock;
  # Its file names are engine-qemu's QEMU_EXECUTABLES and QEMU_FIRMWARE. The firmware goes the same
  # way: Android extracts by name, and QEMU reads it from nativeLibraryDir. The compiled-in store paths
  # go, as nothing on a phone reads them: nix/third-party publishes this, and a path takes its closure
  # with it, which would be QEMU's and glib's outputs with no licence beside them, or the NDK's, whose
  # terms forbid redistributing it.
  jniLibs =
    pkgs.buildPackages.runCommand "pocketnix-qemu-jnilibs" {
      allowedRequisites = [];
    } ''
      dir=$out/arm64-v8a
      mkdir -p $dir
      install -m 755 ${qemu}/bin/qemu-system-aarch64 $dir/libqemu-system-aarch64.so
      install -m 755 ${vhost-device-vsock}/bin/vhost-device-vsock $dir/libvhost-device-vsock.so
      install -m 644 ${firmware} $dir/libedk2-aarch64.so
      # What a phone would otherwise be the first to find wrong: a library that isn't bionic can't be
      # found from nativeLibraryDir, and a 16 KB-page kernel refuses a smaller LOAD alignment.
      for f in $dir/libqemu-system-aarch64.so $dir/libvhost-device-vsock.so; do
        if ${readelf} -dW $f | grep NEEDED | grep -vE '\[lib(c|m|dl)\.so\]'; then
          echo "$f: not linked statically" >&2
          exit 1
        fi
        if ${readelf} -lW $f | grep -E '^ +LOAD' | grep -v '0x4000$'; then
          echo "$f: LOAD isn't 16 KB aligned" >&2
          exit 1
        fi
      done
      ${pkgs.buildPackages.removeReferencesTo}/bin/remove-references-to -t ${qemu} -t ${pkgs.glib} $dir/*
    '';
}
