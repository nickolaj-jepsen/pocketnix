# Part of checks.<system>.wire: the copies of nix/wire.nix's release section that can't
# import it, compared exactly. Flake literals are read by importing the flake as a plain
# expression; the workflows are parsed as YAML, and what their steps name is compared as a
# whole set, so a name or pattern that stops matching fails as a difference.
#
# moduleSettings: the `nix.settings` of a managed guest, which nix/guest/managed.nix sets.
{
  pkgs,
  moduleSettings,
  guestChecks,
}: let
  inherit (pkgs) lib;
  wire = import ./wire.nix;
  inherit (wire.release) assets cache flake;
  inherit (wire.values wire.release.repo) ReleaseSumSuffix;

  render = version: lib.replaceStrings ["%s"] [version];
  nixConfig = {
    extra-substituters = [cache.url];
    extra-trusted-public-keys = [cache.key];
  };
  # Whole values, so that an added substituter or key differs too.
  copies = {
    "flake.nix's nixConfig" = {
      actual = (import ../flake.nix).nixConfig;
      expected = nixConfig;
    };
    "templates/default/flake.nix's nixConfig" = {
      actual = (import ../templates/default/flake.nix).nixConfig;
      expected = nixConfig;
    };
    "nix/guest/managed.nix's nix.settings" = {
      actual = {inherit (moduleSettings) extra-substituters extra-trusted-public-keys;};
      expected = nixConfig;
    };
    "templates/default/flake.nix's pocketnix input" = {
      actual = (import ../templates/default/flake.nix).inputs.pocketnix.url;
      expected = flake.ref;
    };
    "nix/managed/flake.nix's pocketnix input" = {
      actual = (import ./managed/flake.nix).inputs.pocketnix.url;
      expected = "${flake.ref}/${render "@version@" flake.tag}";
    };
  };
  json = name: value: pkgs.writeText name (builtins.toJSON value);

  # What release.yml writes into dist/, by the variable it keeps the version in.
  assetNames = lib.concatMap (e: let
    name = render "$ver" e.value;
  in
    [name] ++ lib.optional e.sums (name + ReleaseSumSuffix))
  assets.entries;
  namesFile = names: pkgs.writeText "release-names" (lib.concatLines names);
  tag = render "$(cat VERSION)" flake.tag;

  workflow = pkgs.writeShellApplication {
    name = "wire-release-workflow";
    runtimeInputs = [pkgs.yq-go pkgs.jq pkgs.gnugrep pkgs.gnused pkgs.diffutils pkgs.coreutils pkgs.zip pkgs.unzip];
    # The `$(cat VERSION)` here is text to find, not to run.
    excludeShellChecks = ["SC2016"];
    text = ''
      # assets <workflow> <file of names> <tag>: the steps' commands name exactly these assets.
      # guard <workflow> <file of names>: a job that publishes has a step refusing an APK with QEMU and
      # no source beside it, and it runs before the publishing step. That step itself is run against
      # dist/s: with QEMU and the source, and with neither, it passes; otherwise it fails.
      # cache <workflow> <name>: every cachix-action and `cachix push` is for this cache, there is
      # an action, and no job that builds the Android SDK (`.#gradle`, `.#qemu-android*`, `nix develop`) lets its
      # action push: the SDK is unfree, and a filter doesn't stop it going in a closure. And no job on
      # an x86_64 runner that builds the checks (`nix flake check` without `--no-build`, or `.#check`) pushes: they hold
      # test closures, the x264-linked video bridge among them. Only aarch64's checks are the guest's.
      # groups <workflow> <names>: its jobs' matrices run exactly these groups of the checks.
      # gate <workflow> <ci workflow file>: a push to main publishes only after ci's whole run on that
      # same commit, and only that commit's SHA is named: in a run `workflow_run` starts, `github.sha`
      # is main's tip, so a tag made from it can be another commit's.
      mode=$1 file=$2
      parsed=$(yq -o=json . "$file")
      case "$mode" in
        assets)
          runs=$(jq -r '[.jobs // {} | .[] | .steps // [] | .[] | .run // empty] | join("\n")' <<<"$parsed")
          diff -u --label "nix/wire.nix's release.assets" <(sort -u "$3") \
            --label "$file" <(grep -oE "pocketnix-[^\"'[:space:])]*" <<<"$runs" | sort -u)
          grep -Fq -- "= \"$4\"" <<<"$runs" || { echo "$file: no step tests the tag is $4" >&2; exit 1; }
          # A job's $ver has to be the release's version.
          unset_ver=$(jq -r --arg line 'ver=$(cat VERSION)' '
            .jobs // {} | to_entries[]
            | ([.value.steps // [] | .[] | .run // "" | split("\n")[]]) as $lines
            | select(any($lines[]; test("pocketnix-")) and (any($lines[]; . == $line) | not))
            | .key' <<<"$parsed")
          [ -z "$unset_ver" ] || { echo "$file: these jobs name assets without ver=\$(cat VERSION): $unset_ver" >&2; exit 1; }
          ;;
        guard)
          steps=$(jq -c '[.jobs // {} | to_entries[] | .value.steps // [] | to_entries[]
            | select(((.value.run // "") | test("libqemu")))]' <<<"$parsed")
          [ "$(jq length <<<"$steps")" = 1 ] || { echo "$file: no one step refuses QEMU without its source" >&2; exit 1; }
          index=$(jq '.[0].key' <<<"$steps")
          jq -e --argjson index "$index" '[.jobs // {} | .[] | select(any(.steps // [] | .[]; (.run // "") | test("libqemu")))
            | .steps | to_entries[] | select((.value.run // "") | test("gh release (create|upload)")) | .key]
            | length > 0 and all(. > $index)' <<<"$parsed" >/dev/null \
            || { echo "$file: the step refusing QEMU doesn't run before its job publishes" >&2; exit 1; }
          jq -r '.[0].value.run' <<<"$steps" > "$TMPDIR/guard.sh"
          version=1.2.3
          # scenario <expect ok|refused> <what the APK holds> <dist file to add, or empty> <size>
          scenario() {
            dir=$(mktemp -d)
            mkdir -p "$dir/dist" "$dir/lib/arm64-v8a"
            echo "$version" > "$dir/VERSION"
            touch "$dir/$2"
            (cd "$dir" && zip -q "dist/pocketnix-$version.apk" "$2")
            [ -z "$3" ] || head -c "$4" /dev/zero > "$dir/dist/$3"
            if (cd "$dir" && bash -e "$TMPDIR/guard.sh") >/dev/null 2>&1; then got=ok; else got=refused; fi
            [ "$got" = "$1" ] || { echo "$file: its guard says $got for an APK holding $2 with [$3] beside it" >&2; exit 1; }
          }
          # The asset's name as the workflow spells it, and for one version and another.
          named=$(grep -F qemu-source "$3" | grep -Fv ${ReleaseSumSuffix})
          src=''${named//\$ver/$version}
          other=''${named//\$ver/9.9.9}
          qemu=lib/arm64-v8a/libqemu-system-aarch64.so
          scenario ok "$qemu" "$src" 1
          scenario ok lib/arm64-v8a/libother.so "" 0
          scenario refused "$qemu" "" 0
          scenario refused "$qemu" "$src" 0
          scenario refused "$qemu" "$other" 1
          ;;
        cache)
          names=$(jq -r '.jobs // {} | .[] | .steps // [] | .[]
            | select((.uses // "") | startswith("cachix/cachix-action")) | .with.name // "(no name)"' <<<"$parsed")
          [ -n "$names" ] || { echo "$file: no cachix-action found" >&2; exit 1; }
          if grep -vFx -- "$3" <<<"$names"; then
            echo "$file: a cachix-action isn't for the cache $3" >&2
            exit 1
          fi
          pushes=$(jq -r '[.jobs // {} | .[] | .steps // [] | .[] | .run // empty] | join("\n")' <<<"$parsed" | grep -oE 'cachix push +[^ ]+' || true)
          if [ -n "$pushes" ] && grep -vFx -- "cachix push $3" <<<"$pushes"; then
            echo "$file: a cachix push isn't to the cache $3" >&2
            exit 1
          fi
          leaking=$(jq -r '.jobs // {} | to_entries[]
            | select(any(.value.steps // [] | .[]; (.run // "") | test("\\.#gradle|\\.#qemu-android|nix develop")))
            | select(any(.value.steps[]; ((.uses // "") | startswith("cachix/cachix-action")) and .with.skipPush != true))
            | .key' <<<"$parsed")
          # A job building those holds them, and its APKs carry QEMU: it publishes through neither door,
          # but for exactly one shape, QEMU's source and then its binaries, by name, on main only: those
          # paths' own derivations hold their closures to themselves.
          publishing=$(jq -r --arg cache "$3" '
            .on as $trigger
            | def lines: [.value.steps // [] | .[] | .run // "" | split("\n")[] | sub("^ +"; "") | sub(" +$"; "")];
              def builds: "source=$(nix build -L .#qemu-android-source --no-link --print-out-paths)",
                "jnilibs=$(nix build -L .#qemu-android-jnilibs --no-link --print-out-paths)";
              def closures: "test \"$(nix path-info -r \"$source\" \"$jnilibs\" | wc -l)\" = 2";
              def pushes: "cachix push \($cache) \"$source\"", "cachix push \($cache) \"$jnilibs\"";
              def actions: [.value.steps[] | select((.uses // "") | startswith("cachix/cachix-action"))];
              def only_qemu_published: lines as $l
                | (.value.if == "github.event_name == \u0027push\u0027")
                and ($trigger.push.branches == ["main"])
                and ($trigger.push.tags == null)
                and (actions | length > 0 and all(.with.skipPush == true))
                and (any(.value.steps[]; (.uses // "") | startswith("actions/upload-artifact")) | not)
                and ($l | map(select(test("\\.#|nix develop|nix run|gradle|cachix |nix copy|nix-store|upload"))) == [builds, pushes])
                and ($l | index(closures)) != null
                and ($l | index(closures)) > ($l | index("jnilibs=$(nix build -L .#qemu-android-jnilibs --no-link --print-out-paths)"))
                and ($l | index(closures)) < ($l | index("cachix push \($cache) \"$source\""));
              .jobs // {} | to_entries[]
              | select(any(.value.steps // [] | .[]; (.run // "") | test("\\.#gradle|\\.#qemu-android|nix develop")))
              | select(any(.value.steps[]; ((.run // "") | test("cachix ")) or ((.uses // "") | startswith("actions/upload-artifact"))))
              | select(only_qemu_published | not)
              | .key' <<<"$parsed")
          [ -z "$publishing" ] || { echo "$file: these jobs build the Android SDK or QEMU and publish: $publishing" >&2; exit 1; }
          checksPushed=$(jq -r '.jobs // {} | to_entries[]
            | select((.value."runs-on" // "") | test("arm") | not)
            | select(any(.value.steps // [] | .[]; (.run // "") | split("\n") | any((test("nix flake check") and (test("--no-build") | not)) or test("\\.#check( |$)"))))
            | select(any(.value.steps[]; (((.uses // "") | startswith("cachix/cachix-action")) and .with.skipPush != true) or ((.run // "") | test("cachix push"))))
            | .key' <<<"$parsed")
          [ -z "$checksPushed" ] || { echo "$file: these jobs build x86_64 checks and push: $checksPushed" >&2; exit 1; }
          [ -z "$leaking" ] || { echo "$file: these jobs build the Android SDK and let cachix-action push: $leaking" >&2; exit 1; }
          ;;
        groups)
          diff -u --label "flake.nix's guestChecks, and cheap" <(tr ' ' '\n' <<<"$3" | sort) \
            --label "$file's jobs" <(jq -r '.jobs // {} | .[] | .strategy.matrix.group // [] | .[]' <<<"$parsed" | sort)
          ;;
        gate)
          ci=$(yq -r .name "$3")
          # GITHUB_SHA is main's tip on workflow_run, not necessarily the tested commit.
          sha=${lib.escapeShellArg "\${{ github.event.workflow_run.head_sha }}"}
          gate="github.event.workflow_run.event == 'push' && github.event.workflow_run.conclusion == 'success' && github.event.workflow_run.head_branch == 'main' && github.event.workflow_run.head_repository.full_name == github.repository"
          jq -e --arg ci "$ci" --arg sha "$sha" --arg gate "$gate" '
            def refs: [.steps[] | select((.uses // "") | startswith("actions/checkout@")) | .with.ref];
            .on == {workflow_run: {workflows: [$ci], types: ["completed"], branches: ["main"]}} and
            (.jobs.version.if | split(" && ") | sort) == ($gate | split(" && ") | sort) and
            (.jobs.version | refs) == [$sha] and
            (.jobs.apk | .needs == "version" and refs == [$sha] and .env.sha == $sha and
              any(.steps[].run // ""; contains("--target \"$sha\"")))' <<<"$parsed" >/dev/null \
            || { echo "$file: publish must follow successful main push CI and build and tag its head SHA" >&2; exit 1; }
          ;;
        *)
          echo "unknown mode $mode" >&2
          exit 2
          ;;
      esac
    '';
  };
  check = lib.getExe workflow;

  # JSON is YAML. Each `refused` differs from `accepted` in the one way its name says.
  fixture = {
    names ? assetNames,
    ver ? "ver=$(cat VERSION)",
    tagTest ? ''test "$GITHUB_REF_NAME" = "${tag}"'',
    cacheStep ? {
      uses = "cachix/cachix-action@v16";
      "with".name = cache.name;
    },
    extraRun ? "true",
    runsOn ? "ubuntu-latest",
  }:
    json "workflow.yml" {
      jobs.publish.runs-on = runsOn;
      jobs.publish.steps = [
        {run = tagTest;}
        cacheStep
        {run = extraRun;}
        {run = lib.concatLines ([ver] ++ map (n: ''touch "dist/${n}"'') names);}
      ];
    };
  oneCharOff = s: lib.substring 0 (lib.stringLength s - 1) s + "?";
  accepted = fixture {};
  readOnlyCache = {
    uses = "cachix/cachix-action@v16";
    "with" = {
      inherit (cache) name;
      skipPush = true;
    };
  };
  acceptedCache = {
    "a job building the SDK whose action only reads" = fixture {
      cacheStep = readOnlyCache;
      extraRun = "nix run .#gradle -- assembleDebug";
    };
    "a push to the cache" = fixture {extraRun = "cachix push ${cache.name} /nix/store/x";};
    "aarch64 pushing its checks" = fixture {
      extraRun = "nix flake check -L";
      runsOn = "ubuntu-24.04-arm";
    };
    "x86_64 evaluating the checks and pushing" = fixture {extraRun = "nix flake check --no-build --all-systems";};
    "x86_64 building the checks, reading only" = fixture {
      cacheStep = readOnlyCache;
      extraRun = "nix flake check -L";
    };
    "x86_64 building a group of the checks, reading only" = fixture {
      cacheStep = readOnlyCache;
      extraRun = "nix run .#check -- --group cheap";
    };
    "QEMU's source, then its binaries, by name" = qemuPublish {};
  };
  # QEMU's one publishing job; each of `refusedCache`'s differs from it in the one way its name says.
  qemuBuilds = ["source=$(nix build -L .#qemu-android-source --no-link --print-out-paths)" "jnilibs=$(nix build -L .#qemu-android-jnilibs --no-link --print-out-paths)"];
  qemuClosures = ''test "$(nix path-info -r "$source" "$jnilibs" | wc -l)" = 2'';
  qemuPushes = [''cachix push ${cache.name} "$source"'' ''cachix push ${cache.name} "$jnilibs"''];
  qemuPublish = {
    lines ? qemuBuilds ++ [qemuClosures] ++ qemuPushes,
    condition ? "github.event_name == 'push'",
    trigger ? {
      push.branches = ["main"];
      pull_request = {};
    },
    cacheStep ? readOnlyCache,
    extraSteps ? [],
  }:
    json "workflow.yml" {
      on = trigger;
      jobs.publish = {
        "if" = condition;
        steps = [cacheStep {run = lib.concatLines lines;}] ++ extraSteps;
      };
    };
  # `nix run .#check`'s groups: a job for each, or its checks run nowhere.
  groups = ["cheap"] ++ lib.attrNames guestChecks;
  groupJobs = names: json "workflow.yml" {jobs.checks.strategy.matrix.group = names;};
  refusedAssets = {
    "a name one character off" = fixture {names = [(oneCharOff (lib.head assetNames))] ++ lib.tail assetNames;};
    "a name missing" = fixture {names = lib.tail assetNames;};
    "no names" = fixture {names = [];};
    "an extra name" = fixture {names = assetNames ++ ["pocketnix-extra-$ver.bin"];};
    "another version" = fixture {ver = "ver=$(cat VERSION)-rc";};
    "another tag" = fixture {tagTest = ''test "$GITHUB_REF_NAME" = "${tag}x"'';};
  };
  # A guard that does what it should, to show the check takes one, and ways to get it wrong.
  guardRun = name: ''
    ver=$(cat VERSION)
    if unzip -l "dist/pocketnix-$ver.apk" | grep libqemu >/dev/null; then
      test -s "${name}"
    fi
  '';
  sourceName = lib.findFirst (lib.hasInfix "qemu-source") "" assetNames;
  guardFixture = steps: json "workflow.yml" {jobs.publish.steps = steps;};
  publish = {run = "gh release create v1 dist/*";};
  acceptedGuard = guardFixture [
    {run = guardRun "dist/${sourceName}";}
    publish
  ];
  refusedGuard = {
    "no guard" = guardFixture [publish];
    "a guard after the publish" = guardFixture [
      publish
      {run = guardRun "dist/${sourceName}";}
    ];
    "a guard that's never refused" = guardFixture [
      {run = guardRun "VERSION";}
      publish
    ];
    "a guard that only warns" = guardFixture [
      {run = lib.replaceStrings [''tar.gz"''] [''tar.gz" || echo missing''] (guardRun "dist/${sourceName}");}
      publish
    ];
    "a guard in a job that doesn't publish" = json "workflow.yml" {
      jobs = {
        guarded.steps = [{run = guardRun "dist/${sourceName}";}];
        publishes.steps = [publish];
      };
    };
    "a guard for another name" = guardFixture [
      {run = guardRun "dist/${oneCharOff sourceName}";}
      publish
    ];
  };
  refusedCache = {
    "a cache one character off" = fixture {
      cacheStep = {
        uses = "cachix/cachix-action@v16";
        "with".name = oneCharOff cache.name;
      };
    };
    "no cache step" = fixture {cacheStep = {run = "true";};};
    "a push to another cache" = fixture {extraRun = "cachix push ${oneCharOff cache.name} /nix/store/x";};
    "x86_64 building the checks under an action that pushes" = fixture {extraRun = "nix flake check -L";};
    "x86_64 building a group of the checks under an action that pushes" = fixture {extraRun = "nix run .#check -- --group cheap";};
    "x86_64 building the checks and pushing by hand" = fixture {
      cacheStep = readOnlyCache;
      extraRun = "nix flake check -L\ncachix push ${cache.name} /nix/store/x";
    };
    "QEMU's binaries pushed before their source" = qemuPublish {
      lines = qemuBuilds ++ [qemuClosures] ++ lib.reverseList qemuPushes;
    };
    "QEMU's binaries pushed with no source" = qemuPublish {
      lines = qemuBuilds ++ [qemuClosures (lib.last qemuPushes)];
    };
    "QEMU's source pushed with no binaries" = qemuPublish {
      lines = qemuBuilds ++ [qemuClosures (lib.head qemuPushes)];
    };
    "a third push beside QEMU's" = qemuPublish {
      lines = qemuBuilds ++ [qemuClosures] ++ qemuPushes ++ [''cachix push ${cache.name} "$other"''];
    };
    "QEMU pushed by a result link" = qemuPublish {
      lines = qemuBuilds ++ [qemuClosures "cachix push ${cache.name} ./result" (lib.last qemuPushes)];
    };
    "another attribute built beside QEMU's" = qemuPublish {
      lines = ["nix build .#qemu-android"] ++ qemuBuilds ++ [qemuClosures] ++ qemuPushes;
    };
    "QEMU's source from another attribute" = qemuPublish {
      lines = ["source=$(nix build -L .#qemu-android --no-link --print-out-paths)" (lib.last qemuBuilds) qemuClosures] ++ qemuPushes;
    };
    "gradle beside QEMU's publish" = qemuPublish {
      lines = qemuBuilds ++ ["nix run .#gradle -- assembleDebug" qemuClosures] ++ qemuPushes;
    };
    "nix develop beside QEMU's publish" = qemuPublish {
      lines = qemuBuilds ++ ["nix develop --command true" qemuClosures] ++ qemuPushes;
    };
    "an uploaded artifact beside QEMU's publish" = qemuPublish {
      extraSteps = [{uses = "actions/upload-artifact@v4";}];
    };
    "a copy by hand beside QEMU's publish" = qemuPublish {
      lines = qemuBuilds ++ [qemuClosures] ++ qemuPushes ++ ["nix copy --to s3://x /nix/store/x"];
    };
    "a watching cachix beside QEMU's publish" = qemuPublish {
      lines = ["cachix watch-store ${cache.name} &"] ++ qemuBuilds ++ [qemuClosures] ++ qemuPushes;
    };
    "QEMU's publish under an action that pushes" = qemuPublish {
      cacheStep = {
        uses = "cachix/cachix-action@v16";
        "with".name = cache.name;
      };
    };
    "QEMU's publish on every event" = qemuPublish {condition = "true";};
    "QEMU's publish on any branch" = qemuPublish {trigger.push = {};};
    "QEMU's publish on a tag" = qemuPublish {
      trigger.push = {
        branches = ["main"];
        tags = ["v*"];
      };
    };
    "QEMU's publish without checking its closures" = qemuPublish {lines = qemuBuilds ++ qemuPushes;};
    "QEMU's closures checked after the push" = qemuPublish {
      lines = qemuBuilds ++ qemuPushes ++ [qemuClosures];
    };
    "QEMU's closures checked before the binaries are built" = qemuPublish {
      lines = [(lib.head qemuBuilds) qemuClosures (lib.last qemuBuilds)] ++ qemuPushes;
    };
    "gradle under an action that pushes" = fixture {extraRun = "nix run .#gradle -- assembleDebug";};
    "nix develop under an action that pushes" = fixture {extraRun = "nix develop --command ./gradlew assembleRelease";};
    "a job building gradle that pushes by hand" = fixture {
      cacheStep = readOnlyCache;
      extraRun = "nix run .#gradle -- assembleDebug; cachix push ${cache.name} /nix/store/x";
    };
    "a job building QEMU that pushes by hand" = fixture {
      cacheStep = readOnlyCache;
      extraRun = "nix build .#qemu-android-jnilibs; cachix push ${cache.name} /nix/store/x";
    };
    "the QEMU cross build under an action that pushes" = fixture {extraRun = "nix build .#qemu-android-jnilibs";};
    "gradle with an action filtering what it pushes" = fixture {
      cacheStep = {
        uses = "cachix/cachix-action@v16";
        "with" = {
          inherit (cache) name;
          pushFilter = "android-sdk";
        };
      };
      extraRun = "nix run .#gradle -- assembleDebug";
    };
  };
in
  pkgs.runCommand "pocketnix-wire-release-check" {} ''
    same() { diff -u --label "nix/wire.nix's release" "$2" --label "$1" "$3"; }
    refused() { # <what> <command...>
      what=$1; shift
      if "$@" >/dev/null 2>&1; then
        echo "the check itself is broken: it let through $what" >&2
        exit 1
      fi
    }

    # The check itself: what it must take, and what it must not.
    ${check} assets ${accepted} ${namesFile assetNames} ${lib.escapeShellArg tag}
    ${check} cache ${accepted} ${lib.escapeShellArg cache.name}
    ${lib.concatStrings (lib.mapAttrsToList (what: file: ''
        ${check} cache ${file} ${lib.escapeShellArg cache.name} || { echo "the check itself is broken: it refused "${lib.escapeShellArg what} >&2; exit 1; }
      '')
      acceptedCache)}
    ${lib.concatStrings (lib.mapAttrsToList (what: file: ''
        refused ${lib.escapeShellArg what} ${check} assets ${file} ${namesFile assetNames} ${lib.escapeShellArg tag}
      '')
      refusedAssets)}
    ${lib.concatStrings (lib.mapAttrsToList (what: file: ''
        refused ${lib.escapeShellArg what} ${check} cache ${file} ${lib.escapeShellArg cache.name}
      '')
      refusedCache)}
    ${check} guard ${acceptedGuard} ${namesFile assetNames}
    ${lib.concatStrings (lib.mapAttrsToList (what: file: ''
        refused ${lib.escapeShellArg what} ${check} guard ${file} ${namesFile assetNames}
      '')
      refusedGuard)}
    refused 'a key one character off' same fixture ${json "key" cache.key} ${json "key-off" (oneCharOff cache.key)}

    ${lib.concatStrings (lib.mapAttrsToList (label: c: ''
        same ${lib.escapeShellArg label} ${json "expected" c.expected} ${json "actual" c.actual}
      '')
      copies)}
    ${check} assets ${../.github/workflows/release.yml} ${namesFile assetNames} ${lib.escapeShellArg tag}
    ${check} guard ${../.github/workflows/release.yml} ${namesFile assetNames}
    ${check} cache ${../.github/workflows/release.yml} ${lib.escapeShellArg cache.name}
    ${check} cache ${../.github/workflows/ci.yml} ${lib.escapeShellArg cache.name}
    ${check} groups ${groupJobs groups} ${lib.escapeShellArg (toString groups)}
    refused 'a group no job runs' ${check} groups ${groupJobs (lib.tail groups)} ${lib.escapeShellArg (toString groups)}
    ${check} groups ${../.github/workflows/ci.yml} ${lib.escapeShellArg (toString groups)}
    ${check} guard ${../.github/workflows/prerelease.yml} ${namesFile assetNames}
    ${check} gate ${../.github/workflows/prerelease.yml} ${../.github/workflows/ci.yml}
    ${check} cache ${../.github/workflows/prerelease.yml} ${lib.escapeShellArg cache.name}
    touch $out
  ''
