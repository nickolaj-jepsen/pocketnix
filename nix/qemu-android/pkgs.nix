# The aarch64 Android cross package set: the app's NDK, at API 34 (its minSdk). Every host library
# builds static only, so an executable links bionic alone dynamically.
{nixpkgs}: let
  ndkOverlay = final: _prev: {
    androidndkPkgs_28 = final.callPackage ./ndk.nix {inherit nixpkgs;};
  };
  staticLibs = _final: prev: {
    stdenv = prev.stdenvAdapters.makeStaticLibraries prev.stdenv;
  };
  # Only what QEMU and libslirp link: nixpkgs' glib drags in bash, sysprof, selinux,
  # libmount, elfutils and gettext, which don't cross-build for bionic.
  minimalLibs = final: prev: let
    proxyLibintl = final.buildPackages.fetchurl {
      url = "https://github.com/frida/proxy-libintl/archive/refs/tags/0.5.tar.gz";
      hash = "sha256-96HL11ebqvV1xm+dmftilemwaEoosJWWfP2heFdZUwM=";
    };
  in {
    glib = prev.glib.overrideAttrs (old: {
      outputs = ["out" "dev"];
      buildInputs = [old.setupHook];
      # Static glib's .pc lists these in Requires.private, so its users need them too.
      propagatedBuildInputs = [final.zlib final.libffi final.pcre2];
      nativeBuildInputs = with final.buildPackages; [meson ninja pkg-config perl python3 python3Packages.packaging];
      # Replaces makeStaticLibraries' mesonFlags, so it restates them.
      mesonFlags = [
        "-Ddefault_library=static"
        "-Dselinux=disabled"
        "-Dxattr=false"
        "-Dlibmount=disabled"
        "-Dman-pages=disabled"
        "-Ddocumentation=false"
        "-Dtests=false"
        "-Dinstalled_tests=false"
        "-Dnls=disabled"
        "-Dsysprof=disabled"
        "-Dintrospection=disabled"
        "-Dlibelf=disabled"
        "-Dglib_debug=disabled"
        "-Ddtrace=disabled"
        "-Dsystemtap=disabled"
      ];
      # bionic has no libintl: glib's bundled stub, from meson's package cache (no download).
      postUnpack = ''
        mkdir -p $sourceRoot/subprojects/packagecache
        cp ${proxyLibintl} $sourceRoot/subprojects/packagecache/proxy-libintl-0.5.tar.gz
      '';
      passthru = (old.passthru or {}) // {inherit proxyLibintl;};
      postInstall = "";
      preFixup = "";
      postFixup = "";
      separateDebugInfo = false;
    });
    # sljit calls secure_getenv, which bionic lacks; glib doesn't use the JIT.
    pcre2 = prev.pcre2.overrideAttrs {
      configureFlags = ["--disable-jit" "--disable-symvers"];
    };
    dtc = (prev.dtc.override {pythonSupport = false;}).overrideAttrs (old: {
      buildInputs = [];
      mesonFlags = (old.mesonFlags or []) ++ ["-Dyaml=disabled" "-Dtools=false"];
    });
    libslirp = import ./slirp-resolv-conf.nix prev.libslirp;
  };
in
  import nixpkgs {
    # The NDK's prebuilt toolchain and androidenv are x86_64 only.
    localSystem = "x86_64-linux";
    crossSystem = {
      config = "aarch64-unknown-linux-android";
      rust.rustcTarget = "aarch64-linux-android";
      androidSdkVersion = "34";
      androidNdkVersion = "28";
      useAndroidPrebuilt = true;
    };
    config = {
      allowUnfree = true;
      android_sdk.accept_license = true;
    };
    overlays = [ndkOverlay];
    crossOverlays = [staticLibs minimalLibs];
  }
