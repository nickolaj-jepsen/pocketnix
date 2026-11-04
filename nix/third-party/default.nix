# What publishing the APK's Nix-built executables owes, for the x86_64 flake outputs and Gradle:
# `notices` (the app's Licences screen), `tarball` (QEMU's corresponding source, a release asset and on
# the cache) and `jniLibs` (the executables with their notices, as CI pushes them). Only `jniLibs`
# builds QEMU, and it holds nothing of the build; `notices`, `tarball` and `check` don't need the NDK.
{
  nixpkgs,
  qemuAndroid ? import ../qemu-android {inherit nixpkgs;},
}: let
  inherit (qemuAndroid) pkgs qemu vhost-device-vsock;
  inherit (pkgs) lib;
  build = pkgs.buildPackages;
  version = lib.fileContents ../../VERSION;
  nixpkgsLock = (lib.importJSON ../../flake.lock).nodes.nixpkgs.locked;
  cacheUrl = (import ../wire.nix).release.cache.url;
  components = import ./components.nix {inherit pkgs qemu vhost-device-vsock;};
  changes = import ./qemu-changes.nix;

  # The nixpkgs tree's own files, by name.
  fromNixpkgs = p: lib.isDerivation p || lib.hasPrefix "${nixpkgs}/" (toString p);
  patchName = p:
    if lib.isDerivation p
    then p.name
    else baseNameOf (toString p);
  nixpkgsPatches = d: map patchName (lib.filter fromNixpkgs (d.patches or []));

  stated = date: what: files: why: "${date}  ${what}: ${lib.concatStringsSep ", " files}\n  ${why}\n";
  statementText = build.writeText "pocketnix-qemu-changes-text" (''
      Changes to QEMU and libslirp in pocketnix ${version}

      The executable libqemu-system-aarch64.so in this app is a modified version of
      QEMU ${qemu.version}, and libslirp ${pkgs.libslirp.version} inside it is modified too. The files
      changed, and when:

    ''
    + lib.concatMapStrings (c: "${stated c.date "QEMU, nix/qemu-android/${c.patch}" c.files c.what}\n") changes.qemu
    + "${stated changes.qemuPostPatch.date "QEMU, nix/qemu-android/qemu.nix" changes.qemuPostPatch.files changes.qemuPostPatch.what}\n"
    + "${stated changes.libslirpPostPatch.date "libslirp, nix/qemu-android/slirp-resolv-conf.nix" changes.libslirpPostPatch.files changes.libslirpPostPatch.what}\n"
    + ''
      As well as these, nixpkgs ${nixpkgsLock.rev} (committed @pinned@)
      applies its own changes: in its expressions, under recipe/nixpkgs in the source
      archive, and in these patches, under sources/ there, in order:

    ''
    + lib.concatStrings (lib.mapAttrsToList (_: c: let
      patches = nixpkgsPatches c.drv;
    in
      lib.optionalString (patches != []) "  ${c.name}: ${lib.concatStringsSep ", " patches}\n")
    (lib.filterAttrs (_: c: c ? drv) components.source))
    + ''

      QEMU's source, with these changes and the recipe that applies them, is published
      beside this app's APK as pocketnix-qemu-source-${version}.tar.gz, and beside the
      binaries on the pocketnix binary cache.
    '');
  # A date from the pin, so a bump can't leave it stale.
  statement = build.runCommand "pocketnix-qemu-changes" {} ''
    sed "s/@pinned@/$(date -u -d @${toString nixpkgsLock.lastModified} +%F)/" ${statementText} > $out
  '';

  shellArgs = lib.escapeShellArgs;
  # The same fetched crates as the cross build's, by the same hash; its own vendor step runs the
  # cross cargo, which would put the NDK in this derivation's closure.
  cargoDeps = pkgs.pkgsBuildBuild.vhost-device-vsock.cargoDeps;
  srcOf = c: c.src or c.drv.src;
  versionOf = c: c.version or c.drv.version;
  row = c: texts:
    lib.escapeShellArgs [c.name (versionOf c) c.licence c.upstream c.carried (lib.concatStringsSep "," (c.files or []))] + " " + texts;

  # Files named in the tsv; the app reads them by the paths the row gives.
  notices =
    build.runCommand "pocketnix-qemu-notices-${version}" {
      # Text only: anything of the build in here would ship in every APK.
      allowedRequisites = [];
      nativeBuildInputs = [pkgs.pkgsBuildBuild.cargo pkgs.pkgsBuildBuild.rustc];
    } ''
      mkdir -p $out/texts
      export HOME=$TMPDIR
      textsOf() { (cd $out && find "texts/$1" -type f | LC_ALL=C sort | paste -sd,); }
      row() { # <name> <version> <licence> <upstream> <carried> <files> <texts>
        printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$@" >> $out/native.tsv
      }
      extract() { # <key> <src> <path...>
        key=$1 src=$2
        shift 2
        mkdir -p "$out/texts/$key"
        if [ -d "$src" ]; then
          for f in "$@"; do cp -r "$src/$f" "$out/texts/$key/"; done
        else
          top=$({ tar tf "$src" || true; } | head -1 | cut -d/ -f1)
          paths=()
          for f in "$@"; do paths+=("$top/$f"); done
          tar xf "$src" -C "$out/texts/$key" --strip-components=1 "''${paths[@]}"
        fi
        chmod -R u+w "$out/texts/$key"
      }
      # Each file's first comment that holds a notice.
      headers() { # <key> <dir>
        find "$2" -type f \( -name '*.c' -o -name '*.h' \) | LC_ALL=C sort | while read -r f; do
          awk -v name="$(basename "$f")" 'BEGIN { IGNORECASE = 1 }
            /\/\*/ { c = 1; b = "" }
            c { b = b $0 "\n" }
            c && /\*\// { c = 0; if (b ~ /copyright/) { printf "%s:\n%s\n", name, b; exit } }' "$f"
        done > "$out/texts/$1/file-headers.txt"
      }

      ${lib.concatStrings (lib.mapAttrsToList (key: c: ''
          extract ${key} ${srcOf c} ${shellArgs c.texts}
          ${lib.optionalString (c ? headers) ''headers ${key} ${srcOf c}/${c.headers}''}
          ${lib.optionalString (key == "qemu") ''cp ${statement} $out/texts/qemu/CHANGES.txt''}
          row ${row c ''"$(textsOf ${key})"''}
        '')
        components.source)}

      ${lib.concatStrings (lib.mapAttrsToList (key: c:
        lib.optionalString (c ? texts) ''
          extract ${key} ${c.src} ${shellArgs c.texts}
          row ${row c ''"$(textsOf ${key})"''}
        '')
      components.other)}
      ${lib.concatStrings (lib.mapAttrsToList (key: c:
        lib.optionalString (c ? committed || c ? headerOf) ''
          mkdir -p $out/texts/${key}
          ${lib.concatMapStrings (t: "cp ${../../third-party/texts + "/${t}"} $out/texts/${key}/${t}\n") (c.committed or [])}
          ${lib.optionalString (c ? headerOf) "sed -n '1,/\\*\\//p' ${c.headerOf} > $out/texts/${key}/LICENSE"}
          chmod -R u+w $out/texts/${key}
          row ${row c ''"$(textsOf ${key})"''}
        '')
      components.other)}

      # The crates vhost-device-vsock really builds for this target: cargo resolves features and
      # target-only dependencies, which the vendor directory, for the whole workspace, doesn't.
      deps=${cargoDeps}/source-registry-0
      cp -r ${vhost-device-vsock.src} src
      chmod -R u+w src
      mkdir -p src/.cargo
      printf '[source.crates-io]\nreplace-with = "vendored"\n[source.vendored]\ndirectory = "%s"\n' "$deps" > src/.cargo/config.toml
      (cd src/vhost-device-vsock && cargo tree --offline --locked -e normal --prefix none \
        --target ${pkgs.stdenv.hostPlatform.rust.rustcTarget} --format '{p}|{l}|{r}') \
        | sed 's/ (\*)$//' | LC_ALL=C sort -u > crates

      # A licence nobody has read fails here: add it once it has been read, with what it asks of a
      # binary. Copyleft crates (`copyleft`) go in the source archive.
      permissive='^(MIT|Apache-2\.0|BSD-2-Clause|BSD-3-Clause|Unlicense|Unicode-3\.0|BSL-1\.0|Zlib|ISC)$'
      copyleft='^(MPL-2\.0)$'
      touch $out/copyleft-crates
      mkdir -p $out/texts/crates
      while IFS='|' read -r spec licence repo; do
        case $spec in */build/*) continue ;; esac
        crate=''${spec%% *}
        crateVersion=''${spec#* v}
        crateVersion=''${crateVersion%% *}
        [ -n "$licence" ] || { echo "crate $crate declares no licence" >&2; exit 1; }
        needsSource=
        hasOr=
        for token in $(printf '%s' "$licence" | tr -s '()/ ' '\n'); do
          case $token in
            OR) hasOr=1 ;;
            AND | WITH) ;;
            *)
              if printf '%s' "$token" | grep -qE "$copyleft"; then
                needsSource=1
              elif ! printf '%s' "$token" | grep -qE "$permissive"; then
                echo "crate $crate is under $licence: nobody has read $token" >&2
                exit 1
              fi
              ;;
          esac
        done
        carried="static in ${components.vsockFile}"
        case $spec in *proc-macro*) carried="a build-time macro of ${components.vsockFile}" ;; esac
        if [ -n "$needsSource" ] && [ -z "$hasOr" ]; then
          echo "$crate-$crateVersion" >> $out/copyleft-crates
          carried="$carried; its source is in the release's QEMU source archive"
        fi
        texts=
        add() {
          sum=$(sha256sum "$1" | cut -c1-16)
          cp "$1" "$out/texts/crates/$sum"
          chmod u+w "$out/texts/crates/$sum"
          texts="$texts''${texts:+,}texts/crates/$sum"
        }
        for f in $(find "$deps/$crate-$crateVersion" -maxdepth 1 -type f | grep -iE '/(LICEN[CS]E|COPYING|NOTICE|COPYRIGHT|UNLICENSE)[^/]*$' | LC_ALL=C sort); do
          add "$f"
        done
        ${lib.concatStrings (lib.mapAttrsToList (crate: ts: ''
          if [ "$crate" = ${crate} ]; then
            ${lib.concatMapStrings (t: "add ${../../third-party/texts + "/${t}"}\n") ts}
          fi
        '')
        components.crateTexts)}
        [ -n "$texts" ] || { echo "crate $crate has no licence file: name its repository's in crateTexts" >&2; exit 1; }
        row "$crate" "$crateVersion" "$licence" "$repo" "$carried" "" "$texts"
      done < crates
    '';

  # On a cache there's no APK around a binary, so this path answers for itself: the licences, the changes,
  # and where its source is. The source's path is text, not a reference, or a cold `nix develop` would
  # download 150 MB of it.
  sourcePath = builtins.unsafeDiscardStringContext "${source.tarball}";
  jniLibsReadme = build.writeText "README.md" ''
    # QEMU and vhost-device-vsock for pocketnix ${version}

    What pocketnix's APK carries, for arm64 Android, under `jniLibs/`. Modified QEMU under the GNU GPL
    v2: `licences/texts/qemu/COPYING` is the licence, `CHANGES.txt` says what's changed and when, and
    `licences/native.tsv` lists every component in these files with its licence and texts.

    The complete corresponding source is on the same cache, under this store path:

        ${sourcePath}

    Fetch it with `nix copy --from ${cacheUrl} ${sourcePath}`, or from this repository's flake at the
    same commit with `nix build .#qemu-android-source`.
  '';
  jniLibs =
    build.runCommand "pocketnix-qemu-android-${version}" {
      allowedRequisites = [];
    } ''
      mkdir -p $out/jniLibs
      cp -r ${qemuAndroid.jniLibs}/. $out/jniLibs/
      cp -r ${notices} $out/licences
      cp ${statement} $out/CHANGES.txt
      cp ${jniLibsReadme} $out/README.md
      chmod -R u+w $out

      # Every executable here has its notice, and each notice's file is here.
      (cd $out/jniLibs/arm64-v8a && ls | LC_ALL=C sort) > carried
      cut -f6 $out/licences/native.tsv | tr , '\n' | grep . | LC_ALL=C sort -u > named
      diff -u --label "the files under jniLibs/" carried --label "the files licences/native.tsv names" named >&2 \
        || { echo "these binaries and their notices differ" >&2; exit 1; }
      for f in licences/texts/qemu/COPYING licences/texts/qemu/LICENSE CHANGES.txt; do
        [ -s "$out/$f" ] || { echo "$f is missing, and GPLv2 asks for it with the binary" >&2; exit 1; }
      done
    '';

  source = import ./qemu-source.nix {
    inherit nixpkgs pkgs components statement notices version nixpkgsLock patchName cargoDeps;
  };
in {
  inherit notices statement jniLibs;
  inherit (source) tarball;
  check = devShellEnv:
    import ./check.nix {
      inherit devShellEnv jniLibs;
      inherit pkgs qemu components changes version fromNixpkgs patchName notices nixpkgsLock cargoDeps;
      inherit (source) tarball sourceFile;
    };
}
