# qemu-system-aarch64 for Android arm64: TCG, slirp, vhost-user, the virt board and the virtio devices
# the QEMU engine uses. It ships no blobs and its compiled-in data dir is a store path, so firmware
# has to be named on the command line.
{pkgs}: let
  inherit (pkgs) lib;
  # Termux's workaround for termux-packages#12261: bionic's siglongjmp traps (SIGILL) under QEMU's
  # sigaltstack coroutines on some Armv9 phones; this copy lacks the cookie and checksum checks.
  setjmp = pkgs.runCommandCC "android-setjmp-aarch64" {} ''
    mkdir -p $out/lib
    $CC -c -I${./setjmp-aarch64} ${./setjmp-aarch64/setjmp.S} -o $out/lib/setjmp.o
  '';
in
  (pkgs.qemu_test.override {
    minimal = true;
    hostCpuTargets = ["aarch64-softmmu"];
    guestAgentSupport = false;
    seccompSupport = false;
    numaSupport = false;
    uringSupport = false;
    fuseSupport = false;
    capstoneSupport = false;
    tpmSupport = false;
    libiscsiSupport = false;
    pluginsSupport = false;
  }).overrideAttrs (old: {
    pname = "qemu-system-aarch64-android";
    patches = old.patches ++ [./qemu-android.patch ./memfd-dup.patch];
    postPatch =
      old.postPatch
      + ''
        cat > configs/devices/aarch64-softmmu/pocketnix.mak <<'MAK'
        CONFIG_ARM_VIRT=y
        CONFIG_VIRTIO_PCI=y
        CONFIG_VIRTIO_BLK=y
        CONFIG_VIRTIO_NET=y
        CONFIG_VIRTIO_SERIAL=y
        CONFIG_VIRTIO_BALLOON=y
        CONFIG_VIRTIO_RNG=y
        CONFIG_VHOST_USER_VSOCK=y
        MAK
        sed -i 's/^ *//' configs/devices/aarch64-softmmu/pocketnix.mak
        # virt selects ACPI_CXL, whose cxl.c links hw/cxl, which allnoconfig can't enable: use the stub.
        substituteInPlace hw/acpi/meson.build \
          --replace-fail "when: 'CONFIG_ACPI_CXL', if_true: files('cxl.c')" "when: ['CONFIG_ACPI_CXL', 'CONFIG_CXL'], if_true: files('cxl.c')"
        cat >> hw/acpi/cxl-stub.c <<'C'
        void build_cxl_dsm_method(Aml *dev) { g_assert_not_reached(); }
        void cxl_build_cedt(GArray *table_offsets, GArray *table_data, BIOSLinker *linker,
                            const char *oem_id, const char *oem_table_id, CXLState *cxl_state)
        {
            g_assert_not_reached();
        }
        C
        # With no blobs, every virtio-net-pci, the board's default NIC included, would fail on its
        # PXE ROM unless told romfile=. Firmware has its own virtio-net driver.
        substituteInPlace hw/virtio/virtio-net-pci.c --replace-fail 'k->romfile = "efi-virtio.rom";' ""
      '';
    buildInputs = with pkgs; [glib zlib dtc libslirp];
    # makeWrapper's hook depends on a bash built for the host; nothing here is wrapped.
    nativeBuildInputs = lib.filter (p: (p.name or "") != "make-shell-wrapper-hook") old.nativeBuildInputs;
    configureFlags = [
      "--disable-strip"
      "--cross-prefix=${pkgs.stdenv.cc.targetPrefix}"
      "--target-list=aarch64-softmmu"
      "--without-default-features"
      "--without-default-devices"
      "--with-devices-aarch64=pocketnix"
      "--disable-docs"
      "--disable-tools"
      "--disable-guest-agent"
      "--disable-install-blobs"
      "--disable-plugins"
      "--disable-rust"
      "--disable-werror"
      "--enable-tcg"
      "--enable-slirp"
      "--enable-fdt=system"
      "--enable-vhost-user"
      "--enable-trace-backends=nop"
      "-Dprefer_static=true"
      # Runs on 16 KB-page devices.
      "--extra-ldflags=-Wl,-z,max-page-size=16384"
    ];
    # QEMU's tests and blobs aren't wanted; keep only the system binary.
    postInstall = "";
    postFixup = ''
      rm -rf $out/share $out/libexec $out/include
    '';
    # An object, not an archive, so its hidden definitions win over libc.so's; QEMU's configure
    # drops non-flag words from --extra-ldflags, so it goes in through the cc wrapper.
    env = (old.env or {}) // {NIX_CFLAGS_LINK = "${setjmp}/lib/setjmp.o";};
    separateDebugInfo = false;
    outputs = ["out"];
  })
