# `nix run .#gradle -- <tasks>`: ./gradlew with the devshell's Android setup,
# and the real agent, compositor, foot, sshd and native terminal that the JVM tests opt into.
{
  pkgs,
  pocketnix,
  pocketnix-compositor,
  ghostty,
  thirdParty,
}: let
  android = import ./android.nix {inherit pkgs ghostty thirdParty;};
  compositorTests = pkgs.callPackage ./compositor.nix {withTests = true;};
in
  pkgs.writeShellApplication {
    name = "gradle";
    runtimeInputs = android.packages ++ [pkgs.git pkgs.coreutils];
    runtimeEnv =
      android.env
      // {
        POCKETNIX_AGENT = pkgs.lib.getExe' pocketnix "pocketnix-agent";
        POCKETNIX_COMPOSITOR = pkgs.lib.getExe pocketnix-compositor;
        POCKETNIX_FOOT = pkgs.lib.getExe pkgs.foot;
        # ssh-keygen sits beside it.
        POCKETNIX_SSHD = pkgs.lib.getExe' pkgs.openssh "sshd";
        POCKETNIX_GHOSTTY_JNI = "${ghostty.jni}/lib";
        inherit (compositorTests) FONTCONFIG_FILE;
      };
    text = ''
      cd "$(git rev-parse --show-toplevel)"
      exec ./gradlew "$@"
    '';
  }
