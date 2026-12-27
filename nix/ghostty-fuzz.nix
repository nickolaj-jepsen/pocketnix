# checks.<system>.ghostty-fuzz: libFuzzer over feature-terminal's native shim and libghostty-vt, built with the
# safety checks the app ships and coverage counters on the library's Zig. A failure's log has the crashing input in hex.
# Sixty seconds by default: `FUZZ_SECONDS=600 nix build --impure -L .#checks.x86_64-linux.ghostty-fuzz` runs ten minutes.
{
  pkgs,
  ghostty,
}: let
  fromEnv = builtins.getEnv "FUZZ_SECONDS";
  seconds =
    if fromEnv == ""
    then "60"
    else fromEnv;
  build = sanitizers: out: ''
    clang -g -O1 -fsanitize=${sanitizers} -DGHOSTTY_STATIC \
      -I${ghostty.instrumentedLib}/include -I${ghostty.shim} \
      ${ghostty.shim}/ghostty_shim.c ${ghostty.shim}/ghostty_input.c ${ghostty.shim}/ghostty_render.c ${../feature-terminal/src/test/cpp/ghostty_fuzz.c} \
      ${ghostty.instrumentedLib}/lib/libghostty-vt.a -lm -o ${out}
  '';
in
  pkgs.runCommand "pocketnix-ghostty-fuzz-${seconds}s" {
    nativeBuildInputs = [pkgs.clang pkgs.xxd];
    # The sanitizers' own instrumentation; the wrapper's fortify would fight it.
    hardeningDisable = ["all"];
    # What takes longest to build of it: CI keeps it (.github/workflows/ci.yml).
    passthru.library = ghostty.instrumentedLib;
  } ''
    ${build "fuzzer" "fuzz"}
    ${build "fuzzer,address" "fuzz-asan"}

    # Runs a fuzzer with its arguments, and fails printing what it found.
    run() {
      status=0
      "$@" -artifact_prefix=$PWD/crash- >fuzz.log 2>&1 || status=$?
      tail -n 100 fuzz.log
      for crash in crash-*; do
        [ -e "$crash" ] || continue
        echo "$crash:"
        xxd "$crash" | head -n 400
      done
      [ "$status" = 0 ] || exit 1
    }

    # A fixed seed: a failure repeats, and each new input to this derivation is a new run anyway. No ASan here, whose
    # shadow memory grows with each terminal's mmaps until it passes any limit (a quarter MiB a run, measured), which
    # also keeps the limit a real test for a leak. Only the shim is instrumented for ASan, so it reads the corpus once.
    mkdir corpus
    run ./fuzz corpus ${ghostty.fuzzSeeds} \
      -seed=1 -max_total_time=${seconds} -timeout=30 -rss_limit_mb=4096 -max_len=65536 -print_final_stats=1
    run ./fuzz-asan corpus ${ghostty.fuzzSeeds} -runs=0 -timeout=30 -rss_limit_mb=0 -max_len=65536 -print_final_stats=1
    touch $out
  ''
