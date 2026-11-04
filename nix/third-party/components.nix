# What the APK's Nix-built native executables hold. `source` is each thing whose source the
# release archive carries: QEMU and whatever is static in it, by pname as `linked` finds them, plus
# what a library unpacks into itself (`within`). `linked` walks what QEMU's build really links, and
# nix/third-party/check.nix fails when the two differ. Licences are read from each component's files.
{
  pkgs,
  qemu,
  vhost-device-vsock,
}: let
  inherit (pkgs) lib;
  qemuFile = "libqemu-system-aarch64.so";
  vsockFile = "libvhost-device-vsock.so";
  staticInQemu = "static in ${qemuFile}";
in {
  inherit qemuFile vsockFile vhost-device-vsock;

  linked = let
    inputs = d: lib.filter lib.isDerivation ((d.buildInputs or []) ++ (d.propagatedBuildInputs or []));
    entry = d: {
      key = d.pname;
      drv = d;
    };
  in
    builtins.genericClosure {
      startSet = map entry (inputs qemu);
      operator = e: map entry (inputs e.drv);
    };

  source = {
    qemu = {
      name = "QEMU";
      drv = qemu;
      # Its LICENSE: "The QEMU emulator as a whole is released under the GNU General Public License, version 2."
      licence = "GPL-2.0-only";
      upstream = "https://www.qemu.org";
      carried = "${qemuFile}, modified";
      files = [qemuFile];
      texts = ["COPYING" "COPYING.LIB" "LICENSE"];
    };
    glib = {
      name = "GLib";
      drv = pkgs.glib;
      licence = "LGPL-2.1-or-later";
      upstream = "https://gitlab.gnome.org/GNOME/glib";
      carried = staticInQemu;
      texts = ["COPYING" "LICENSES"];
    };
    proxy-libintl = {
      name = "proxy-libintl";
      within = pkgs.glib;
      version = "0.5";
      src = pkgs.glib.proxyLibintl;
      # libintl.c's header; its COPYING is the LGPL's 2.0 text.
      licence = "LGPL-2.0-or-later";
      upstream = "https://github.com/frida/proxy-libintl";
      carried = staticInQemu;
      texts = ["COPYING"];
    };
    dtc = {
      name = "libfdt (dtc)";
      drv = pkgs.dtc;
      # README.license and libfdt's SPDX tags: only the library is built, and it's dual-licensed.
      licence = "GPL-2.0-or-later OR BSD-2-Clause";
      upstream = "https://git.kernel.org/pub/scm/utils/dtc/dtc.git";
      carried = staticInQemu;
      texts = ["BSD-2-Clause" "GPL" "README.license"];
    };
    libslirp = {
      name = "libslirp";
      drv = pkgs.libslirp;
      # src's SPDX tags; `headers` collects the files' own notices, as LICENSE holds only one author's.
      licence = "BSD-3-Clause AND MIT";
      upstream = "https://gitlab.freedesktop.org/slirp/libslirp";
      carried = "${staticInQemu}, modified";
      texts = ["COPYRIGHT" "LICENSE"];
      headers = "src";
    };
    pcre2 = {
      name = "PCRE2";
      drv = pkgs.pcre2;
      licence = "BSD-3-Clause";
      upstream = "https://github.com/PCRE2Project/pcre2";
      carried = staticInQemu;
      texts = ["LICENCE.md"];
    };
    libffi = {
      name = "libffi";
      drv = pkgs.libffi;
      licence = "MIT";
      upstream = "https://github.com/libffi/libffi";
      carried = "linked with ${qemuFile} through GLib";
      texts = ["LICENSE"];
    };
    zlib = {
      name = "zlib";
      drv = pkgs.zlib;
      licence = "Zlib";
      upstream = "https://zlib.net";
      carried = staticInQemu;
      texts = ["LICENSE"];
    };
  };

  # Static in an executable, with nothing asking for their source beside it. The NDK's are in every
  # native library it links, and go by their committed texts so that nothing here needs the NDK.
  other = {
    vhost-device-vsock = {
      name = "vhost-device-vsock";
      inherit (vhost-device-vsock) version;
      src = vhost-device-vsock.src;
      licence = "Apache-2.0 OR BSD-3-Clause";
      upstream = "https://github.com/rust-vmm/vhost-device";
      carried = vsockFile;
      files = [vsockFile];
      texts = ["LICENSE-APACHE" "LICENSE-BSD-3-Clause"];
    };
    edk2 = {
      name = "edk2";
      # The image itself, unpacked and read: it says edk2-stable202408 and holds OpenSSL 3.0.9 (in TlsDxe,
      # "3.0.9" and "OpenSSL Default Provider"), the LZMA SDK and libfdt. pc-bios/README's tag and
      # edk2-licenses.txt's OpenSSL 1.1.1 licence, with its advertising clause, are stale: QEMU's roms/edk2
      # holds OpenSSL 3.0.9 too. A new image changes `imagePin`, and all this needs reading again.
      version = "edk2-stable202408, in QEMU ${qemu.version}";
      src = qemu.src;
      image = "pc-bios/edk2-aarch64-code.fd.bz2";
      imagePin = "c023444108b7a132fdebf70c4765cd2dd9af2a9ff7d001a743aaabe87c20a458";
      licence = "BSD-2-Clause-Patent, with OpenSSL 3.0.9 (Apache-2.0), the LZMA SDK (public domain) and libfdt (BSD-2-Clause)";
      upstream = "https://github.com/tianocore/edk2";
      carried = "libedk2-aarch64.so: QEMU's edk2-aarch64-code.fd without its padding; its source is QEMU's roms/edk2";
      files = ["libedk2-aarch64.so"];
      texts = [
        "roms/edk2/License.txt"
        "roms/edk2/CryptoPkg/Library/OpensslLib/openssl/LICENSE.txt"
        "roms/edk2/MdeModulePkg/Library/LzmaCustomDecompressLib/LZMA-SDK-README.txt"
        "pc-bios/edk2-licenses.txt"
      ];
    };
    rust-std = {
      name = "Rust standard library";
      inherit (pkgs.buildPackages.rustc) version;
      licence = "MIT OR Apache-2.0";
      upstream = "https://github.com/rust-lang/rust";
      carried = "static in ${vsockFile}";
      committed = ["rust-LICENSE-MIT.txt" "Apache-2.0.txt"];
    };
    llvm-runtime = {
      name = "LLVM compiler-rt builtins and libunwind";
      version = "from NDK ${pkgs.androidndkPkgs_28.ndkVersion}";
      licence = "Apache-2.0 WITH LLVM-exception";
      upstream = "https://github.com/llvm/llvm-project";
      carried = "linked by the NDK into every native library";
      committed = ["llvm-compiler-rt-LICENSE.txt" "llvm-libunwind-LICENSE.txt"];
    };
    bionic-crt = {
      name = "bionic's CRT objects";
      version = "from NDK ${pkgs.androidndkPkgs_28.ndkVersion}";
      licence = "BSD-2-Clause";
      upstream = "https://android.googlesource.com/platform/bionic";
      carried = "linked by the NDK into every native library";
      committed = ["bionic-crt-LICENSE.txt"];
    };
    setjmp = {
      name = "bionic's setjmp, by way of Termux";
      version = "";
      licence = "BSD-2-Clause";
      upstream = "https://github.com/termux/termux-packages/issues/12261";
      carried = "linked into ${qemuFile}, modified";
      headerOf = ../qemu-android/setjmp-aarch64/setjmp.S;
    };
  };

  # A crate with no licence file of its own, and what its repository's holds.
  crateTexts = {
    vhost = ["rust-vmm-vhost-BSD-3-Clause.txt" "Apache-2.0.txt"];
    vhost-user-backend = ["rust-vmm-vhost-BSD-3-Clause.txt" "Apache-2.0.txt"];
  };
}
