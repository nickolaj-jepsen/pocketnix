# pocketnix-qemu-source-$version.tar.gz: QEMU's corresponding source as GPLv2 section 3 asks, sitting
# beside the APK that carries the binary. Upstream's own files byte for byte, the patches in order, and
# the recipe. Holds nothing built, and no toolchain: the NDK is only named, in the recipe.
{
  nixpkgs,
  pkgs,
  components,
  statement,
  notices,
  version,
  nixpkgsLock,
  patchName,
  cargoDeps,
}: let
  inherit (pkgs) lib;
  build = pkgs.buildPackages;
  root = "pocketnix-qemu-source-${version}";

  # Upstream's name for what it published; a fetched tree becomes a tarball in the archive.
  sourceFile = key: c: let
    src = c.src or c.drv.src;
  in
    if (src.outputHashMode or "flat") == "recursive"
    then "${key}-${c.version or c.drv.version}-source.tar.gz"
    else if lib.hasPrefix key src.name
    then src.name
    else "${key}-${src.name}";

  recipeFlake = build.writeText "flake.nix" ''
    # QEMU and vhost-device-vsock for pocketnix ${version}'s APK, on the nixpkgs that built them.
    {
      inputs.nixpkgs.url = "github:${nixpkgsLock.owner}/${nixpkgsLock.repo}/${nixpkgsLock.rev}";
      outputs = {nixpkgs, ...}: let
        android = import ./qemu-android {inherit nixpkgs;};
      in {
        packages.x86_64-linux = {
          inherit (android) qemu vhost-device-vsock;
          jniLibs = android.jniLibs;
        };
      };
    }
  '';

  readme = build.writeText "README.md" ''
    # QEMU's source for pocketnix ${version}

    pocketnix's APK carries a modified QEMU as `lib/arm64-v8a/libqemu-system-aarch64.so`. This
    archive is its complete corresponding source under the GNU GPL v2, section 3: QEMU's and every
    library's static in it, the patches, and what controls the build.

    - `CHANGES.txt`: what's modified, and when.
    - `MANIFEST.tsv`: every file under `sources/` with its sha256.
    - `sources/<component>/`: upstream's file as published, or a tarball of the fetched tree if
      upstream published none, with `patches/`, applied in their order.
    - `sources/crates/`: the Rust crates of `libvhost-device-vsock.so` whose licences ask for their
      source beside the binary.
    - `recipe/`: the Nix expressions that build it, on nixpkgs ${nixpkgsLock.rev}. `recipe/nixpkgs/`
      is that nixpkgs' expressions for these packages; `recipe/qemu-android/` is pocketnix's own.

    ## Rebuilding

    On x86_64 Linux with Nix and flakes, with no other file of pocketnix's:

    ```bash
    nix build ./recipe#qemu
    ```

    Nix fetches each source named in the recipe, and takes it from the store if it's there: `nix-store
    --add-fixed sha256 <file>` puts a file of `sources/` there, under its upstream name. The result is
    the same derivation as pocketnix's release builds (`nix eval --raw ./recipe#qemu.drvPath`). The
    build's compiler is the Android NDK, which nixpkgs fetches from Google under its own terms and which
    this archive doesn't hold. Android's C library comes with the phone.
  '';

  add = key: c: ''
    dir=sources/${key}
    mkdir -p "$root/$dir"
    src=${c.src or c.drv.src}
    if [ -d "$src" ]; then
      tar --sort=name --mtime=@0 --owner=0 --group=0 --numeric-owner --mode=u+w -C "$src" -cf - . | gzip -n > "$root/$dir/${sourceFile key c}"
    else
      cp "$src" "$root/$dir/${sourceFile key c}"
    fi
    ${lib.concatImapStrings (i: p: ''
      mkdir -p "$root/$dir/patches"
      cp ${p} "$root/$dir/patches/${lib.fixedWidthNumber 2 i}-${patchName p}"
    '') (c.drv.patches or [])}
  '';

  # meta.position names each package's expression in the nixpkgs tree.
  expressionDir = c:
    lib.removePrefix "${nixpkgs}/" (builtins.dirOf (lib.head (lib.splitString ":" c.drv.meta.position)));

  tree =
    build.runCommand "pocketnix-qemu-source-tree-${version}" {
      # Sources and text: this is what proves nothing of a build got in.
      allowedRequisites = [];
    } ''
      root=$out/${root}
      mkdir -p "$root/recipe/nixpkgs"
      ${lib.concatStrings (lib.mapAttrsToList add components.source)}
      for crate in $(cat ${notices}/copyleft-crates); do
        mkdir -p "$root/sources/crates"
        tar --sort=name --mtime=@0 --owner=0 --group=0 --numeric-owner --mode=u+w -C ${cargoDeps}/source-registry-0 -cf - "$crate" \
          | gzip -n > "$root/sources/crates/$crate.tar.gz"
      done
      cp ${readme} "$root/README.md"
      cp ${statement} "$root/CHANGES.txt"
      cp ${recipeFlake} "$root/recipe/flake.nix"
      cp -r ${../qemu-android} "$root/recipe/qemu-android"
      ${lib.concatStrings (lib.mapAttrsToList (_key: c: let
        dir = expressionDir c;
      in ''
        mkdir -p "$root/recipe/nixpkgs/$(dirname ${dir})"
        cp -r ${nixpkgs}/${dir} "$root/recipe/nixpkgs/${dir}"
      '') (lib.filterAttrs (_: c: c ? drv) components.source))}
      chmod -R u+w "$root"
      (cd "$root" && find sources -type f | LC_ALL=C sort | while read -r f; do
        printf '%s\t%s\n' "$f" "$(sha256sum "$f" | cut -d' ' -f1)"
      done > MANIFEST.tsv)
    '';
in {
  inherit sourceFile;
  tarball =
    build.runCommand root {
      allowedRequisites = [];
    } ''
      mkdir $out
      tar --sort=name --mtime=@0 --owner=0 --group=0 --numeric-owner --mode=u+w -C ${tree} -cf - ${root} | gzip -n > $out/${root}.tar.gz
    '';
}
