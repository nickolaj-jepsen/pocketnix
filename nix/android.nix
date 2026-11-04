# What Gradle needs to build the app: the devshell's and `nix run .#gradle`'s.
# pkgs needs allowUnfree and android_sdk.accept_license; ghostty is nix/ghostty.nix.
{
  pkgs,
  ghostty,
  # nix/third-party, from the flake's own nixpkgs: `pkgs.path` is another store copy of it, and a build
  # from that is another store path than the one CI pushes.
  thirdParty,
}: let
  buildToolsVersion = "36.0.0";
  ndkVersion = "28.2.13676358";
  sdk =
    (pkgs.androidenv.composeAndroidPackages {
      # The app compiles against 36.1, the terminal modules against 36.
      platformVersions = ["36" "36.1"];
      buildToolsVersions = [buildToolsVersion];
      includeNDK = true;
      # AGP's default NDK; it tries to download any other into the read-only SDK.
      ndkVersions = [ndkVersion];
    }).androidsdk;
  sdkRoot = "${sdk}/libexec/android-sdk";
in {
  packages = [pkgs.jdk21 pkgs.android-tools];
  env = {
    ANDROID_HOME = sdkRoot;
    ANDROID_SDK_ROOT = sdkRoot;
    JAVA_HOME = pkgs.jdk21.home;
    # AGP fetches a dynamically linked aapt2 from Maven, which can't run on NixOS.
    GRADLE_OPTS = "-Dorg.gradle.project.android.aapt2FromMavenOverride=${sdkRoot}/build-tools/${buildToolsVersion}/aapt2";
    # Native code from Nix, one variable per module that packages it, which reads it from its build.gradle.kts.
    # The path CI pushes: the APK takes only these directories of it, not its README or CHANGES.txt.
    POCKETNIX_QEMU_JNILIBS = "${thirdParty.jniLibs}/jniLibs";
    # Their licences and ours: the app's notices (the third-party-notices plugin reads it).
    POCKETNIX_QEMU_NOTICES = "${thirdParty.jniLibs}/licences";
    POCKETNIX_GHOSTTY_VT = "${ghostty.android "${sdkRoot}/ndk/${ndkVersion}"}";
  };
}
