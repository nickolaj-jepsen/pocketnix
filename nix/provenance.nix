# checks.<system>.provenance: nix/provenance-check.py over the tree, and over fixtures it has to refuse.
{pkgs}: let
  inherit (pkgs) lib;
  # All tracked text the check reads: what a flake source holds, without what no rule looks at.
  src = lib.fileset.toSource {
    root = ./..;
    fileset = lib.fileset.fileFilter (f: !(f.hasExt "png" || f.hasExt "jar")) ./..;
  };
in
  pkgs.runCommand "pocketnix-provenance-check" {nativeBuildInputs = [pkgs.python3];} ''
    python3 ${./provenance-check.py} ${src}

    # refuses <what> <fixture setup>: the check on a small tree must fail.
    fixture() {
      rm -rf t
      mkdir -p t/third-party t/terminal-view/src t/own
      printf 'terminal-view/\tLib\tGPL\thttps://example.org\tabc\tmanifest\n' > t/third-party/source-provenance.tsv
      printf 'Lib\tabc\tGPL\thttps://example.org\tx\t\t\n' > t/third-party/project.tsv
      echo 'class Kept {}' > t/terminal-view/src/Kept.java
      sha256sum_of=$(cd t && sha256sum terminal-view/src/Kept.java)
      echo "$sha256sum_of" > t/third-party/termux-base.sha256
    }
    fixture
    python3 ${./provenance-check.py} t || { echo "the base fixture should pass" >&2; exit 1; }

    refuses() {
      if python3 ${./provenance-check.py} t 2>/dev/null; then
        echo "the check let through: $1" >&2
        exit 1
      fi
    }

    fixture
    printf '// Copyright 2024 Someone\n' > t/own/Claims.kt
    refuses "a claim outside any row"

    fixture
    echo 'class Kept { int changed; }' > t/terminal-view/src/Kept.java
    refuses "a changed file with no mark"

    fixture
    echo 'class New {}' > t/terminal-view/src/New.java
    refuses "a new file with no mark"

    fixture
    printf '// Modified by the pocketnix project, 2026-11-04: nothing.\nclass Kept {}\n' > t/terminal-view/src/Kept.java
    printf '%s\n' "$(cd t && sha256sum terminal-view/src/Kept.java)" > t/third-party/termux-base.sha256
    refuses "an unchanged file claiming a change"

    fixture
    printf 'gone/\tLib\tGPL\thttps://example.org\tabc\tverbatim\n' >> t/third-party/source-provenance.tsv
    refuses "a row with no files"

    fixture
    printf 'Lib\tabc\tMIT\thttps://example.org\tx\t\t\n' > t/third-party/project.tsv
    refuses "a row that disagrees with the notices"

    fixture
    printf 'terminal-view/\tOwn\tGPL-2.0\thttps://example.org\t-\town code; its text is third-party/gone.txt\n' >> t/third-party/source-provenance.tsv
    refuses "a GPL-2.0 row whose text doesn't exist"

    touch $out
  ''
