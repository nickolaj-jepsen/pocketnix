# checks.x86_64-linux.third-party: the archive and the notices against the build's real inputs, walked
# from QEMU's derivation rather than taken from nix/third-party/components.nix. Reads derivations'
# attributes but builds none of them.
{
  pkgs,
  qemu,
  components,
  changes,
  devShellEnv,
  jniLibs,
  version,
  nixpkgsLock,
  fromNixpkgs,
  patchName,
  notices,
  tarball,
  sourceFile,
  cargoDeps,
}: let
  inherit (pkgs) lib;
  build = pkgs.buildPackages;
  lines = name: list: build.writeText name (lib.concatLines list);
  real =
    [
      {
        key = "qemu";
        drv = qemu;
      }
    ]
    ++ components.linked;

  bundled = lib.attrNames (lib.filterAttrs (_: c: c ? within && lib.hasInfix (builtins.unsafeDiscardStringContext "${c.src}") (builtins.unsafeDiscardStringContext (c.within.postUnpack or ""))) components.source);
  expectedLinked = lib.naturalSort (map (e: e.key) real ++ bundled);
  listed = lib.naturalSort (lib.attrNames components.source);

  # What the archive must hold under sources/, from the real inputs.
  sourceFiles =
    lib.concatMap (e:
      ["sources/${e.key}/${sourceFile e.key e}"]
      ++ lib.imap1 (i: p: "sources/${e.key}/patches/${lib.fixedWidthNumber 2 i}-${patchName p}") (e.drv.patches or []))
    real
    ++ map (key: "sources/${key}/${sourceFile key components.source.${key}}") bundled;

  compareSource = key: src: file: ''
    if [ -d ${src} ]; then
      mkdir unpacked
      tar xzf ${file} -C unpacked || fail "${key}: the archive has no ${file}"
      diff -r ${src} unpacked >&2 || fail "${key}: the archive's source isn't the build's"
      rm -rf unpacked
    else
      cmp ${src} ${file} >&2 || fail "${key}: the archive's source isn't the build's"
    fi
  '';

  nonFree = map (e: e.key) (lib.filter (e: lib.any (l: !(l.free or true)) (lib.toList (e.drv.meta.license or []))) (real
    ++ [
      {
        key = "vhost-device-vsock";
        drv = components.vhost-device-vsock;
      }
    ]));

  # By name, not by context: this check doesn't build QEMU.
  discard = builtins.unsafeDiscardStringContext;
  publishedPath = discard "${jniLibs}";

  ownPatches = map patchName (lib.filter (p: !fromNixpkgs p) qemu.patches);
  pins = {
    "qemu-android.patch" = builtins.hashFile "sha256" ../qemu-android/qemu-android.patch;
    "memfd-dup.patch" = builtins.hashFile "sha256" ../qemu-android/memfd-dup.patch;
    "qemu.nix's postPatch" = builtins.hashString "sha256" qemu.postPatch;
    "slirp-resolv-conf.nix's postPatch" = builtins.hashString "sha256" pkgs.libslirp.postPatch;
  };
  pinned = {
    "qemu-android.patch" = (lib.findFirst (c: c.patch == "qemu-android.patch") {} changes.qemu).pin or "";
    "memfd-dup.patch" = (lib.findFirst (c: c.patch == "memfd-dup.patch") {} changes.qemu).pin or "";
    "qemu.nix's postPatch" = changes.qemuPostPatch.pin;
    "slirp-resolv-conf.nix's postPatch" = changes.libslirpPostPatch.pin;
  };
  pinLines = attrs: lines "pins" (lib.mapAttrsToList (k: v: "${k} ${v}") attrs);
  patchFiles = c: ../qemu-android + "/${c.patch}";

  # A toolchain's directories, wherever they'd land; upstream's own firmware under pc-bios isn't one.
  toolchain = "(^|/)(android-ndk[^/]*/|ndk-bundle/|toolchains/llvm/|platform-tools/|build-tools/[0-9]|platforms/android-[0-9]|libclang_rt[^/]*\\.a$)";
in
  build.runCommand "pocketnix-third-party-check" {} ''
    fail() { echo "$*" >&2; exit 1; }
    same() { # <label> <expected> <label> <actual>
      diff -u --label "$1" "$2" --label "$3" "$4" >&2 || fail "$1 and $3 differ"
    }

    same "what QEMU's build links" ${lines "linked" expectedLinked} \
      "nix/third-party/components.nix's source" ${lines "listed" listed}
    same "nothing unfree" /dev/null "QEMU's inputs with an unfree licence" ${lines "unfree" nonFree}

    # What the app builds from is the one path CI pushes, or the cache would never be used.
    same "the path CI pushes" ${lines "published" ["${publishedPath}/jniLibs" "${publishedPath}/licences"]} \
      "what nix/android.nix gives Gradle" ${lines "gradle" [(discard devShellEnv.POCKETNIX_QEMU_JNILIBS) (discard devShellEnv.POCKETNIX_QEMU_NOTICES)]}

    # The firmware image whose contents components.nix states.
    top=$({ tar tf ${components.other.edk2.src} || true; } | head -1 | cut -d/ -f1)
    tar xf ${components.other.edk2.src} -O "$top/${components.other.edk2.image}" | sha256sum | cut -d' ' -f1 > image-pin
    same "QEMU's firmware image (read what it holds, then update edk2 in nix/third-party/components.nix)" image-pin \
      "the pin" ${lines "pin" [components.other.edk2.imagePin]}

    # The statement of changes.
    same "the patches qemu.nix adds" ${lines "own" ownPatches} \
      "nix/third-party/qemu-changes.nix" ${lines "stated" (map (c: c.patch) changes.qemu)}
    same "what makes the changes (update the date and pin in nix/third-party/qemu-changes.nix)" ${pinLines pins} \
      "the pins" ${pinLines pinned}
    ${lib.concatMapStrings (c: ''
        grep '^+++ b/' ${patchFiles c} | sed -e 's|^+++ b/||' -e 's/[[:space:]].*$//' | LC_ALL=C sort -u > touched
        same "the files ${c.patch} touches" touched "the statement's" ${lines "stated" (lib.sort (a: b: a < b) c.files)}
      '')
      changes.qemu}

    # The archive against the real inputs: every source byte for byte, every patch, nothing else.
    tar xzf ${tarball}/pocketnix-qemu-source-${version}.tar.gz
    cd pocketnix-qemu-source-${version}
    ${lib.concatMapStrings (e: ''
        ${compareSource e.key e.drv.src "sources/${e.key}/${sourceFile e.key e}"}
        ${lib.concatImapStrings (i: p: ''
          cmp ${p} sources/${e.key}/patches/${lib.fixedWidthNumber 2 i}-${patchName p} >&2 || fail "${e.key}: the archive's patch ${patchName p} isn't the build's"
        '') (e.drv.patches or [])}
      '')
      real}
    ${lib.concatMapStrings (key: compareSource key components.source.${key}.src "sources/${key}/${sourceFile key components.source.${key}}") bundled}
    for crate in $(cat ${notices}/copyleft-crates); do
      mkdir unpacked
      tar xzf "sources/crates/$crate.tar.gz" -C unpacked || fail "$crate: its licence asks for its source, and the archive has none"
      diff -r "${cargoDeps}/source-registry-0/$crate" "unpacked/$crate" >&2 || fail "$crate: the archive's source isn't the build's"
      rm -rf unpacked
    done
    (cat ${lines "expected" sourceFiles}; sed 's|^|sources/crates/|; s|$|.tar.gz|' ${notices}/copyleft-crates) | LC_ALL=C sort > expected
    find sources -type f | LC_ALL=C sort > present
    same "the build's inputs" expected "the archive's sources/" present
    cut -f1 MANIFEST.tsv > manifest
    same "the archive's sources/" present "MANIFEST.tsv" manifest
    sha256sum --quiet -c <(awk -F'\t' '{print $2 "  " $1}' MANIFEST.tsv) >&2 || fail "MANIFEST.tsv's hashes aren't the files'"

    # The recipe is what built it.
    diff -r ${../qemu-android} recipe/qemu-android >&2 || fail "the recipe isn't nix/qemu-android"
    grep -qF "/${nixpkgsLock.rev}" recipe/flake.nix || fail "the recipe's nixpkgs isn't the flake's"

    # Nothing built and no toolchain: no binary outside upstream's published sources, and no toolchain's
    # directories inside them. An unfree store path would have failed the tree's allowedRequisites.
    find . -type f | grep -vE '^\./sources/[^/]+/[^/]+$' | while read -r f; do
      case "$(head -c4 "$f" | od -An -tx1 | tr -d ' \n')" in
        7f454c46 | 213c6172 | 504b0304 | cafebabe) fail "$f is a binary, in an archive of sources" ;;
      esac
    done
    if find . | grep -E '${toolchain}'; then fail "the archive holds a toolchain's files"; fi
    for f in $(find sources -type f -name '*.tar.*'); do
      if tar tf "$f" | grep -E '${toolchain}'; then fail "$f holds a toolchain's files"; fi
    done

    # The statement in both places it's published.
    cmp CHANGES.txt ${notices}/texts/qemu/CHANGES.txt >&2 || fail "the archive and the APK state different changes"

    touch $out
  ''
