# nixpkgs' androidndkPkgs_28, on the NDK nix/android.nix builds the app with, and able to build
# anything that runs configure or meson. Its wrapper passes `-target aarch64-linux-android` with no API
# level, so clang never defines __ANDROID_MIN_SDK_VERSION__ and bionic's headers hide every API ≥ 21
# symbol (memfd_create, __fread_chk). The versioned triple also defines __ANDROID_API__, and the
# wrapper's own -D then fails configure probes as -Werror,-Wmacro-redefined.
{
  nixpkgs,
  config,
  lib,
  androidenv,
  buildPackages,
  pkgs,
  targetPackages,
  stdenv,
}: let
  ndkVersion = "28.2.13676358";
  compose = envs:
    (envs.composeAndroidPackages {
      includeNDK = true;
      inherit ndkVersion;
    }).ndk-bundle;
  ndk = import "${nixpkgs}/pkgs/development/androidndk-pkgs/androidndk-pkgs.nix" {
    inherit config lib;
    inherit (buildPackages) makeWrapper autoPatchelfHook;
    inherit (pkgs) stdenv runCommand wrapBintoolsWith wrapCCWith;
    llvmPackages = pkgs.llvmPackages_19;
    buildAndroidndk = compose buildPackages.buildPackages.androidenv;
    androidndk = compose androidenv;
    targetAndroidndkPkgs = targetPackages.androidndkPkgs_28;
  };
in
  ndk
  // {
    inherit ndkVersion;
    clang = ndk.clang.overrideAttrs (old: {
      postFixup =
        old.postFixup
        + ''
          sed -i -e 's/-D__ANDROID_API__=[0-9]*//g' \
            -e 's/-target aarch64-linux-android /-target aarch64-linux-android${stdenv.targetPlatform.androidSdkVersion} /' \
            $out/nix-support/cc-cflags
          grep -q 'aarch64-linux-android${stdenv.targetPlatform.androidSdkVersion} ' $out/nix-support/cc-cflags
        '';
    });
  }
