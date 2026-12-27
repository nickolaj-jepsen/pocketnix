# libghostty-vt, by ghostty's own build.zig: per ABI for the app, and for the desktop for the JVM tests and the fuzzer.
{
  pkgs,
  nixpkgs,
  zig-overlay,
  src,
}: let
  inherit (pkgs) lib;
  # The tag's own header, so a bump of the input can't leave a stale version behind.
  version = lib.head (builtins.match ''.*#define GHOSTTY_VT_VERSION "([^"]+)".*'' (builtins.readFile "${src}/include/ghostty/vt/version.h"));
  # The app's minSdk: Zig's Android target takes the API level as its ABI version.
  androidApi = "34";
  androidAbis = {
    arm64-v8a = "aarch64-linux-android";
    x86_64 = "x86_64-linux-android";
  };
  zig =
    (import zig-overlay {
      inherit pkgs nixpkgs;
      inherit (pkgs.stdenv.hostPlatform) system;
    })."0.17.1";
  deps = pkgs.callPackage "${src}/deps/packages.nix" {zig_0_17 = zig;};

  # Safety checks on (a panic aborts where ReleaseFast would run on past undefined behaviour): a native
  # fault powers off the VM either way, but garbage in memory could do worse first.
  lib-vt = {
    name,
    target,
    env ? {},
    postPatch ? "",
  }:
    pkgs.stdenvNoCC.mkDerivation {
      pname = "libghostty-vt-${name}";
      inherit version src env postPatch;
      # A static library needs nothing of the store: its debug info only names Zig's, the NDK's and the SDK's
      # sources, and as references those would put gigabytes, unfree ones too, in the closure of all that links it.
      __structuredAttrs = true;
      unsafeDiscardReferences.out = true;
      nativeBuildInputs = [zig pkgs.git pkgs.pkg-config];
      dontConfigure = true;
      # The ELF files are Android's or go inside another library.
      dontFixup = true;
      dontInstall = true;
      buildPhase = ''
        runHook preBuild
        export HOME=$TMPDIR
        export ZIG_GLOBAL_CACHE_DIR=$TMPDIR/zig-global
        zig build install \
          --prefix $out \
          --system ${deps} \
          -j$NIX_BUILD_CORES \
          -Demit-lib-vt=true \
          -Dapp-runtime=none \
          -Dtarget=${target} \
          -Doptimize=ReleaseSafe \
          -Dsimd=true \
          -Dlib-version-string=${version}
        runHook postBuild
      '';
    };

  shim = lib.fileset.toSource {
    root = ../feature-terminal/src/main/cpp;
    fileset = lib.fileset.unions [
      ../feature-terminal/src/main/cpp/ghostty_shim.c
      ../feature-terminal/src/main/cpp/ghostty_input.c
      ../feature-terminal/src/main/cpp/ghostty_render.c
      ../feature-terminal/src/main/cpp/ghostty_internal.h
      ../feature-terminal/src/main/cpp/ghostty_shim.h
      ../feature-terminal/src/main/cpp/ghostty_jni.c
    ];
  };
  # A plain host target, not this machine's CPU: Nix may build it on one and use it on another.
  host = "${pkgs.stdenv.hostPlatform.parsed.cpu.name}-linux-gnu";
in rec {
  inherit shim;

  hostLib = lib-vt {
    name = "host";
    target = host;
  };

  # With Zig's coverage counters, which libFuzzer reads as its own.
  instrumentedLib = lib-vt {
    name = "instrumented";
    target = host;
    postPatch = ''
      substituteInPlace src/build/GhosttyLibVt.zig --replace-fail \
        'lib.root_module.pic = target.result.os.tag != .freestanding;' \
        'lib.root_module.pic = true; lib.root_module.fuzz = true; lib.root_module.stack_check = false;'
    '';
  };

  # Upstream's own minimized corpus of terminal output.
  fuzzSeeds = "${src}/test/fuzz-libghostty/corpus/stream-cmin";

  # The shim's JNI library for this machine's JVM, as lib/libpocketnix_ghostty.so.
  jni = pkgs.runCommandCC "pocketnix-ghostty-jni" {} ''
    mkdir -p $out/lib
    $CC -shared -fPIC -O2 -fvisibility=hidden -Wall -Werror -DGHOSTTY_STATIC \
      -I${hostLib}/include -I${pkgs.jdk21}/lib/openjdk/include -I${pkgs.jdk21}/lib/openjdk/include/linux \
      ${shim}/ghostty_shim.c ${shim}/ghostty_input.c ${shim}/ghostty_render.c ${shim}/ghostty_jni.c \
      -Wl,--exclude-libs,libghostty-vt.a -Wl,--gc-sections \
      ${hostLib}/lib/libghostty-vt.a -lm \
      -o $out/lib/libpocketnix_ghostty.so
  '';

  # Every ABI as lib/<ANDROID_ABI>/libghostty-vt.a and include/, which feature-terminal's CMakeLists.txt reads.
  android = ndk: let
    abi = name: target:
      lib-vt {
        name = "android-${name}";
        target = "${target}.${androidApi}";
        env.ANDROID_NDK_HOME = ndk;
      };
    libs = lib.mapAttrs abi androidAbis;
  in
    pkgs.runCommand "libghostty-vt-android" {} ''
      ${lib.concatStrings (lib.mapAttrsToList (name: drv: ''
          install -D -m 0644 ${drv}/lib/libghostty-vt.a $out/lib/${name}/libghostty-vt.a
        '')
        libs)}
      cp -r ${libs.arm64-v8a}/include $out/include
    '';
}
