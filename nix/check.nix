# `nix run .#check -- [--no-gradle] [--no-lock] [--group <group>]... [<check>...] [-- <nix build args>...]`:
# this system's checks, as CI's jobs for it build them, then the gradle line CI's android job runs.
# It builds what isn't built yet, the checks that are quick to evaluate first, so a cheap failure
# shows in seconds: then those that evaluate whole systems, then those that boot a guest. The guests
# and gradle run under a lock shared by every checkout on this machine, so concurrent sessions queue
# rather than starve each other's timing-bound tests.
# Naming checks, or a group (one of `guestChecks` in flake.nix, or `cheap` for the rest), asks for those alone.
# --passed <file> writes the store paths of the checks that passed, whether or not others failed.
{
  pkgs,
  guestChecks,
}: let
  inherit (pkgs) lib;
  groupOf = lib.concatMapAttrs (group: names: lib.genAttrs names (_: group)) guestChecks;
  # Cheap to build, but each evaluates NixOS systems: they'd hold the rest back. Only the order depends on this.
  configs = ["managed" "remote-config" "template" "wire-patterns"];
in
  pkgs.writeShellApplication {
    name = "pocketnix-check";
    runtimeInputs = [pkgs.jq pkgs.git pkgs.util-linux pkgs.coreutils];
    text = ''
      gradle=1 lock=1 passed="" names=() groups=() nixArgs=()
      while [ $# -gt 0 ]; do
        case "$1" in
          --no-gradle) gradle= ;;
          --no-lock) lock= ;;
          --group) groups+=("''${2:?--group takes a group}"); shift ;;
          --passed) passed=''${2:?--passed takes a file}; shift ;;
          --) shift; nixArgs=("$@"); break ;;
          -h|--help) sed -n '1,/^{$/p' ${./check.nix} | sed '$d; s/^# \{0,1\}//'; exit 0 ;;
          -*) echo "unknown option $1 (nix build's go after --)" >&2; exit 2 ;;
          *) names+=("$1") ;;
        esac
        shift
      done
      [ $((''${#names[@]} + ''${#groups[@]})) = 0 ] || gradle=

      root=$(git rev-parse --show-toplevel)
      system=$(nix eval --impure --raw --expr builtins.currentSystem)
      elapsed() { echo "$(( $(date +%s) - $1 ))s"; }
      start=$(date +%s)

      # A check's unit is what is evaluated and built with it: its group, or for a cheap one `cheap` or `configs`.
      units=(cheap configs ${lib.escapeShellArgs (lib.attrNames guestChecks)})
      all=$(nix eval --json "$root#checks.$system" --apply builtins.attrNames)
      for n in "''${names[@]}"; do
        jq -e --arg n "$n" 'index($n)' <<<"$all" >/dev/null \
          || { echo "no check $n for $system; there are: $(jq -r 'join(" ")' <<<"$all")" >&2; exit 2; }
      done
      for g in "''${groups[@]}"; do
        [[ " ''${units[*]} " == *" $g "* && $g != configs ]] || { echo "no group $g; there are: cheap ''${units[*]:2}" >&2; exit 2; }
      done
      plan=$(jq -c --argjson groupOf ${lib.escapeShellArg (builtins.toJSON groupOf)} --argjson configs ${lib.escapeShellArg (builtins.toJSON configs)} \
        --arg names "''${names[*]}" --arg groups "''${groups[*]}" '
        ($names | split(" ")) as $names | ($groups | split(" ")) as $groups
        | map({name: ., group: ($groupOf[.] // "cheap")}
            | select(($names + $groups == []) or (.name | IN($names[])) or (.group | IN($groups[])))
            | .unit = (if .group == "cheap" and (.name | IN($configs[])) then "configs" else .group end))
        | group_by(.unit) | map({key: .[0].unit, value: map(.name)}) | from_entries' <<<"$all")

      tmp=$(mktemp -d)
      declare -A evaluating=()
      finish() {
        local status=$?
        [ ''${#evaluating[@]} = 0 ] || kill "''${evaluating[@]}" 2>/dev/null || true
        if [ -n "$passed" ]; then
          jq -r '.[].out' "$tmp"/*.json 2>/dev/null | while read -r out; do
            if nix path-info "$out" >/dev/null 2>&1; then echo "$out"; fi
          done | sort > "$passed" || true
        fi
        rm -rf "$tmp"
        exit "$status"
      }
      trap finish EXIT

      # All at once: evaluating the systems takes longer than building most cheap checks.
      for u in "''${units[@]}"; do
        wanted=$(jq -c --arg u "$u" '.[$u] // empty' <<<"$plan")
        [ -n "$wanted" ] || continue
        echo "evaluating $u: $(jq -r 'join(" ")' <<<"$wanted")" >&2
        nix eval --json "$root#checks.$system" --apply "
          cs: builtins.mapAttrs (_: c: {
            drv = c.drvPath;
            out = c.outPath;
            boots = c ? driverInteractive || (c.bootsAGuest or false);
          }) (builtins.intersectAttrs (builtins.listToAttrs (map (name: { inherit name; value = null; })
            (builtins.fromJSON '''$wanted'''))) cs)" > "$tmp/$u.eval" &
        evaluating[$u]=$!
      done

      # evaluated <unit>: waits for it, and fails if it did or if a cheap check boots a guest.
      evaluated() {
        local pid=''${evaluating[$1]} stray
        unset "evaluating[$1]"
        wait "$pid" || { echo "evaluating $1 failed" >&2; exit 1; }
        mv "$tmp/$1.eval" "$tmp/$1.json"
        echo "evaluated $1 in $(elapsed "$start")" >&2
        case "$1" in
          cheap|configs)
            stray=$(jq -r '[to_entries[] | select(.value.boots) | .key] | join(" ")' "$tmp/$1.json")
            [ -z "$stray" ] || { echo "these boot a guest, and belong in a group of flake.nix's guestChecks: $stray" >&2; exit 1; }
            ;;
        esac
      }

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

      # round <what> <unit>...: builds what isn't built of the units.
      round() {
        local what=$1 s name drv out built=() left=() installables=()
        shift
        while IFS=$'\t' read -r name drv out; do
          if nix path-info "$out" >/dev/null 2>&1; then built+=("$name")
          else left+=("$name"); installables+=("$drv^*"); fi
        done < <(cd "$tmp" && jq -r 'to_entries[] | [.key, .value.drv, .value.out] | @tsv' "''${@/%/.json}")
        [ ''${#built[@]} = 0 ] || echo "already built: ''${built[*]}" >&2
        [ ''${#left[@]} -gt 0 ] || return 0
        [ "$what" != guests ] || takeLock
        s=$(date +%s)
        echo "building $what: ''${left[*]}" >&2
        if nix build --no-link --keep-going "''${nixArgs[@]}" "''${installables[@]}"; then
          echo "$what passed in $(elapsed "$s")" >&2
        else
          echo "$what failed after $(elapsed "$s"); \`nix log <drv>\` prints a failed check's log" >&2
          return 1
        fi
      }

      failed=
      for u in cheap configs; do
        [ -n "''${evaluating[$u]:-}" ] || continue
        evaluated "$u"
        round "$u" "$u" || failed=1
      done
      [ -z "$failed" ] || exit 1
      guests=()
      for u in "''${units[@]}"; do
        [ -n "''${evaluating[$u]:-}" ] || continue
        evaluated "$u"
        guests+=("$u")
      done
      if [ ''${#guests[@]} -gt 0 ]; then round guests "''${guests[@]}" || exit 1; fi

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
