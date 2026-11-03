# Boots the example's AVF disk image with the QEMU engine's own command line
# (`engine-qemu`'s pocketnix-qemu-argv.json) in the build sandbox, the way
# `QemuEngine` launches it: see qemu-engine-test.py for the steps. It runs in a
# network namespace of its own, whose only resolver is the harness's.
{
  lib,
  runCommand,
  callPackage,
  python3,
  qemu,
  vhost-device-vsock,
  libslirp,
  iproute2,
  util-linux,
  image,
}: let
  wire = import ./wire.nix;
  firmware = callPackage ./qemu-android/firmware.nix {inherit (qemu) src;};
  # QEMU loads it through its library path: no second QEMU to build.
  slirp = import ./qemu-android/slirp-resolv-conf.nix libslirp;
in
  runCommand "pocketnix-qemu-engine" {
    nativeBuildInputs = [python3 iproute2 util-linux];
    QEMU = lib.getExe' qemu "qemu-system-aarch64";
    VSOCK = lib.getExe' vhost-device-vsock "vhost-device-vsock";
    FIRMWARE = firmware;
    IMAGE = image;
    ARGV = ../engine-qemu/src/main/resources/pocketnix-qemu-argv.json;
    SLIRP_LIB = "${slirp}/lib";
    PORT = toString (wire.values wire.agent.port).ControlPort;
  } ''
    unshare -rn sh -c 'ip link set lo up && exec python3 ${./qemu-engine-test.py}'
    touch $out
  ''
