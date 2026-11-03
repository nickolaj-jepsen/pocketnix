# Our changes to QEMU and libslirp, as GPLv2 section 2(a) asks: what changed, in which files, and when.
# `pin` is the sha256 of what makes the change, so that changing it without coming here (and giving the
# date) fails nix/third-party/check.nix, which also holds a patch's `files` to the patch.
{
  qemu = [
    {
      patch = "qemu-android.patch";
      pin = "5731757e9acc87e62b19146af9f35dc49f2437bbf280a47005a92c80e158589e";
      date = "2026-11-03";
      files = ["meson.build" "util/oslib-posix.c"];
      what = "Builds for Android's bionic: links the libraries statically but keeps bionic dynamic, finds a static libfdt through its .pc, skips libvhost-user and librt, and replaces shm_open with memfd_create.";
    }
    {
      patch = "memfd-dup.patch";
      pin = "6e1f3afe0425574c48ebc417cf243baeb0567a623bb0394866903c1be7cd66b9";
      date = "2026-11-03";
      files = ["system/physmem.c"];
      what = "On Android, a memory backend's /proc/self/fd/N dups the inherited descriptor instead of opening it, which SELinux refuses for an app's own memfd.";
    }
  ];
  # nix/qemu-android/qemu.nix's postPatch, on top of nixpkgs' own, which `pin`'s hash includes.
  qemuPostPatch = {
    pin = "0cf6717d5fad9ae55b24e0df5a0e3c621039f87cb2ab48134d432af97a690db9";
    date = "2026-11-03";
    files = ["configs/devices/aarch64-softmmu/pocketnix.mak" "hw/acpi/meson.build" "hw/acpi/cxl-stub.c" "hw/virtio/virtio-net-pci.c"];
    what = "Adds a device list for the virt board and the virtio devices used; builds ACPI's CXL support only with CXL, adding stubs for it; removes virtio-net-pci's default ROM, as no blobs ship.";
  };
  # nix/qemu-android/slirp-resolv-conf.nix's postPatch.
  libslirpPostPatch = {
    pin = "3721ce069fb33e44f2e91dc0668e6bcd8f026628d7a2964a6425908bd38528d2";
    date = "2026-11-03";
    files = ["src/slirp.c"];
    what = "Reads the host's resolver from $SLIRP_RESOLV_CONF, as Android has no /etc/resolv.conf.";
  };
}
