# checks.<system>.lint: fast static checks for shell scripts, Python helpers and Nix files.
{pkgs}: let
  inherit (pkgs) lib;
  src = lib.fileset.toSource {
    root = ./..;
    fileset = lib.fileset.unions [
      ../flake.nix
      ../statix.toml
      ../ruff.toml
      ../nix
      ../scripts
    ];
  };
in
  pkgs.runCommand "pocketnix-lint-check" {
    nativeBuildInputs = [pkgs.shellcheck pkgs.ruff pkgs.deadnix pkgs.statix];
  } ''
    cd ${src}
    shopt -s globstar
    shellcheck -S warning scripts/**/*.sh nix/shell-integration/pocketnix.bash
    ruff check --no-cache --config ruff.toml scripts/emulator/*.py
    # --exclude takes every path up to the --.
    deadnix --fail --exclude nix/managed/configuration.nix -- flake.nix nix/
    statix check -c statix.toml flake.nix
    statix check -c statix.toml nix/
    touch $out
  ''
