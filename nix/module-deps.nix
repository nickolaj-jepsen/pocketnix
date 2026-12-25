# checks.<system>.module-deps: every `*/build.gradle.kts`'s project(":…") dependencies
# against docs/architecture.md's "App modules" rule. A module this file has no rule
# for fails, so a new kind of module has to say what it may depend on.
{pkgs}: let
  inherit (pkgs) lib;
  src = lib.fileset.toSource {
    root = ./..;
    fileset = lib.fileset.fileFilter (f: f.name == "build.gradle.kts") ./..;
  };
  check = pkgs.writeShellApplication {
    name = "module-deps";
    runtimeInputs = [pkgs.gnugrep pkgs.gnused pkgs.coreutils];
    text = ''
      # allowed <from> <to>: whether the rule lets a module use another (any configuration).
      allowed() {
        case "$1" in
          app) true ;;
          core | terminal-emulator) false ;;
          core-ui | testing) [ "$2" = core ] ;;
          shell) [[ $2 =~ ^(core|core-ui)$ ]] ;;
          feature-terminal) [[ $2 =~ ^(core|core-ui|terminal-emulator|terminal-view)$ ]] ;;
          feature-*) [[ $2 =~ ^(core|core-ui)$ ]] ;;
          engine-disk) [ "$2" = core ] ;;
          engine-*) [[ $2 =~ ^(core|engine-disk)$ ]] ;;
          terminal-view) [ "$2" = terminal-emulator ] ;;
          *) echo "$1: no rule for this module in nix/module-deps.nix" >&2; false ;;
        esac
      }

      cd "$1"
      bad=0 seen=0
      for file in */build.gradle.kts; do
        from=''${file%%/*}
        while IFS= read -r line; do
          seen=$((seen + 1))
          names=$(grep -oE 'project\((path *= *)?":[^"]+"' <<<"$line" | sed -E 's/.*":([^"]+)"/\1/') || true
          if [ -z "$names" ]; then
            echo "$file: can't read the module in: $line" >&2
            bad=1
            continue
          fi
          for to in $names; do
            if [ "$to" = testing ]; then
              # Fixtures reach only tests, wherever they're used from.
              [[ $line =~ ^[[:space:]]*testImplementation\( ]] && continue
              echo ":$from -> :testing: only on testImplementation" >&2
              bad=1
            elif ! allowed "$from" "$to"; then
              echo ":$from -> :$to: forbidden" >&2
              bad=1
            fi
          done
          # Without line comments, which declare nothing.
        done < <(sed 's#//.*##' "$file" | grep -E '(^|[^[:alnum:]_.])project\(' || true)
      done
      [ "$seen" -gt 0 ] || { echo "no project dependencies found: is the scan still right?" >&2; bad=1; }
      exit "$bad"
    '';
  };
in
  pkgs.runCommand "pocketnix-module-deps-check" {} ''
    # The check itself: a feature or an engine depending on a feature must fail it.
    for from in feature-a engine-a; do
      mkdir -p "fixture-$from/$from"
      echo 'dependencies { implementation(project(":feature-b")) }' > "fixture-$from/$from/build.gradle.kts"
      if ${lib.getExe check} "fixture-$from" 2>/dev/null; then
        echo "module-deps let :$from depend on :feature-b" >&2
        exit 1
      fi
    done
    ${lib.getExe check} ${src}
    touch $out
  ''
