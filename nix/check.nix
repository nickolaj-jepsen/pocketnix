# `nix run .#check -- [--no-gradle] [--no-lock] [<check>...] [-- <nix build args>...]`: this
# system's checks, as CI's job for it builds them, then the gradle line CI's android job runs.
# It builds what isn't built yet in two rounds, so a cheap failure shows in seconds rather
# than after the VM tests: the cheap checks, then those that boot a guest (a NixOS test, or a
# check marked `bootsAGuest`). Those and gradle run under a lock shared by every checkout on
# this machine, so concurrent sessions queue rather than starve each other's timing-bound tests.
{pkgs}:
pkgs.writeShellApplication {
  name = "pocketnix-check";
  runtimeInputs = [pkgs.jq pkgs.git pkgs.util-linux pkgs.coreutils];
  text = ''
    gradle=1 lock=1 names=() nixArgs=()
    while [ $# -gt 0 ]; do
      case "$1" in
        --no-gradle) gradle= ;;
        --no-lock) lock= ;;
        --) shift; nixArgs=("$@"); break ;;
        -h|--help) sed -n '1,/^{pkgs}:/p' ${./check.nix} | sed '$d; s/^# \{0,1\}//'; exit 0 ;;
        -*) echo "unknown option $1 (nix build's go after --)" >&2; exit 2 ;;
        *) names+=("$1") ;;
      esac
      shift
    done
    # Naming checks asks for those alone.
    [ ''${#names[@]} = 0 ] || gradle=

    root=$(git rev-parse --show-toplevel)
    system=$(nix eval --impure --raw --expr builtins.currentSystem)
    elapsed() { echo "$(( $(date +%s) - $1 ))s"; }

    start=$(date +%s)
    all=$(nix eval --json "$root#checks.$system" --apply builtins.attrNames)
    if [ ''${#names[@]} -gt 0 ]; then
      for n in "''${names[@]}"; do
        jq -e --arg n "$n" 'index($n)' <<<"$all" >/dev/null \
          || { echo "no check $n for $system; there are: $(jq -r 'join(" ")' <<<"$all")" >&2; exit 2; }
      done
      all=$(jq -n '$ARGS.positional' --args "''${names[@]}")
    fi
    echo "evaluating $(jq -r 'join(" ")' <<<"$all")…" >&2
    checks=$(nix eval --json "$root#checks.$system" --apply "
      cs: builtins.mapAttrs (_: c: {
        drv = c.drvPath;
        out = c.outPath;
        boots = c ? driverInteractive || (c.bootsAGuest or false);
      }) (builtins.intersectAttrs (builtins.listToAttrs (map (name: { inherit name; value = null; })
        (builtins.fromJSON '''$all'''))) cs)")
    echo "evaluated in $(elapsed "$start")" >&2

    built=() cheap=() boots=()
    while IFS=$'\t' read -r name out boot; do
      if nix path-info "$out" >/dev/null 2>&1; then built+=("$name")
      elif [ "$boot" = true ]; then boots+=("$name")
      else cheap+=("$name"); fi
    done < <(jq -r 'to_entries[] | [.key, .value.out, .value.boots] | @tsv' <<<"$checks")
    [ ''${#built[@]} = 0 ] || echo "already built: ''${built[*]}" >&2

    # Holds the lock for the rest of the run, and says who holds it while waiting.
    locked=
    takeLock() {
      [ -n "$lock" ] && [ -z "$locked" ] || return 0
      local file=''${XDG_RUNTIME_DIR:-/tmp}/pocketnix-check.lock
      exec {fd}>>"$file"
      if ! flock -n "$fd"; then
        echo "waiting for the machine's check lock, held by: $(cat "$file.holder" 2>/dev/null || echo unknown)" >&2
        flock "$fd"
      fi
      echo "pid $$ in $root since $(date +%H:%M:%S)" > "$file.holder"
      locked=1
    }

    round() {
      local what=$1; shift
      [ $# -gt 0 ] || return 0
      local s installables=()
      s=$(date +%s)
      for n in "$@"; do installables+=("$(jq -r --arg n "$n" '.[$n].drv' <<<"$checks")^*"); done
      echo "building $what: $*" >&2
      if nix build --no-link --keep-going "''${nixArgs[@]}" "''${installables[@]}"; then
        echo "$what passed in $(elapsed "$s")" >&2
      else
        echo "$what failed after $(elapsed "$s"); \`nix log <drv>\` prints a failed check's log" >&2
        exit 1
      fi
    }

    round "the cheap checks" "''${cheap[@]}"
    if [ ''${#boots[@]} -gt 0 ]; then takeLock; fi
    round "the checks that boot a guest" "''${boots[@]}"

    if [ -n "$gradle" ]; then
      takeLock
      s=$(date +%s)
      # The same tasks as .github/workflows/ci.yml's android job.
      echo "running gradle: assembleDebug assembleRelease testDebugUnitTest lintDebug" >&2
      if nix run "$root#gradle" -- assembleDebug assembleRelease testDebugUnitTest lintDebug --console=plain; then
        echo "gradle passed in $(elapsed "$s")" >&2
      else
        echo "gradle failed after $(elapsed "$s")" >&2
        exit 1
      fi
    fi
    echo "all passed in $(elapsed "$start")" >&2
  '';
}
