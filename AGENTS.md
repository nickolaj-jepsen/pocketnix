# Agent notes

Read `docs/architecture.md` first: its design rules are settled. The docs
index is in `README.md`; building, testing and the app's scripted control are
in `docs/development.md`.

## Layout

`docs/architecture.md` maps the directories. Beyond it:

- The app is `dev.nickolaj.pocketnix`; debug builds add `.debug`.
- `terminal-emulator/`, `terminal-view/` are upstream Termux with this project's
  layer on top. Edit them freely, and a changed file's first line says so with a date,
  which `checks.<system>.provenance` enforces: `git log` separates the layers from the
  commit that imported the base, and `third-party/source-provenance.tsv` names it, so an
  upstream fix can be looked for.
- The source directories' own `AGENTS.md` files hold the traps that bite
  there: read the one for the directory you change. A directory with no traps
  has no file.

## Working rules

- CI builds the flake's checks, per system (`.github/workflows/ci.yml`); `nix flake check` runs them all.
- Run `nix fmt` before committing: it formats Nix, Go, Kotlin and Rust (`nix/treefmt.nix`;
  ktlint's rules are in `.editorconfig`). The compositor isn't rustfmt'ed, so
  don't reformat it wholesale.
- Never run a build of your own inside a guest: an unthrottled build pegs the
  whole phone. A managed guest's own rebuild is the product's, throttled
  (`pocketnix.guest.managed.cpuQuota`); start one only through the app.
- Uninstalling the app, clearing its data or `provision --replace` deletes
  the VM's disk: never do it to a phone's working VM without asking.
- Before a device experiment, read what the OS already says: system-wide
  logcat, `dumpsys`, the device's config (`/vendor/etc`), the AOSP source of
  its release branch, the Android version's behaviour-changes page and
  `android --no-metrics docs search`. A soak comes last, and every run states
  which hypothesis it rules out.
- The owner's desktop has a remote aarch64 builder (`builders` in `nix config show`),
  billed per CPU-hour, and Nix sends it aarch64 builds unasked: a rebuilt image,
  `avf-boot` on x86_64, a native `deploy`. When debugging needs the real aarch64 image,
  use it, rather than waiting on a CI push to fill the cache. Just don't rebuild at every
  step: batch the changes, test on a cheaper rung between builds, and see what a build
  would rebuild with `nix build --dry-run`. `--builders ''` keeps a build local, under
  binfmt.
- The owner's Pixel is shared between sessions. Before any adb call, get a go from each
  session working on pocketnix. A go names who stopped what, and is re-checked just before
  the first change, because a stopped-looking agent can resume and an earlier go goes
  stale. Stop your own finished subagents before you release the phone.

## Keeping docs and tests from drifting

Copies of code in docs and tests have drifted here repeatedly; keep one source.

- Docs explain why and how to use; they name the source of truth instead of
  copying it. Module options and their defaults live in the descriptions in the
  modules `nix/options-doc.nix` renders (`docs/options.md` is generated from them by
  `nix run .#options-doc`; the `options-doc` check fails when it's stale),
  constants more than one language shares in `nix/wire.nix` (`nix run .#wire`
  renders them; the `wire` check fails when they're stale), message fields in
  `go/internal/protocol`,
  checks and packages in `flake.nix`, knobs and their `ControlActivity`
  extras in `KnobRegistry.all` (the app's own and each `Feature.knobs`), the
  rows of the settings and of a host's page in `Vm.settingsRows`, `ControlActivity`'s other
  extras in its `EXTRA_*` constants. No timeouts, limits or counts that a constant holds.
- `docs/gui-protocol.md` is the exception: it is the wire spec, and code
  matches it. Code cites its headings (and `docs/architecture.md`'s) by name,
  so grep before renaming one.
- Traps live in the `AGENTS.md` of the directory they bite in, and here
  when they cross directories or come from handling a device; other docs
  point at them.
- Tests assert the facet they're named for: an error's type or key token, not
  its wording; fixture entries by name, not position or count; a condition
  waited on, not a sleep. Expected values are literal examples, not
  recomputed the way the code computes them.
- NixOS tests read expected config from `nodes.<node>.pocketnix.*`, or set
  their own, instead of copying the module's defaults or `example/configuration.nix`.

## Comments

- A comment holds what the code can't: a gotcha, constraint, tradeoff or
  unit. One line where it fits; never narrate the line below it.
- Point at other code by symbol (`[TouchMode]`, `RESCAN_DEBOUNCE`), not by
  file, line, "below" or "above". Name a constant instead of copying its value.
- No lists of callers, cases or options kept elsewhere; they drift.
- No history: plans, steps, spikes, "now", "no longer". Git holds it; keep
  only the lasting why, in the present tense.
- A value hand-copied across languages names its other side in a comment.
- Doc comments state the contract (behaviour, errors, invariants), not the
  steps that implement it.

## Traps (verified on a Pixel 8 Pro, GrapheneOS, Android 17)

- Bulk adb transfers over USB drop the device after ~100–200 MB: push in chunks.
  An uncompressed `adb exec-in` drops it even at 64 MiB (`UsbFfs: Error while
  reading USB block`), and a reconnect loses every `adb forward`.
- The `pm grant`s are per Android user and lost on uninstall.
- The VM dies with the process that started it (virtmgr ties it to that): a crash
  there is a hard power-off of the guest. That's the app's process, or `:vm` with the
  `vmProcess` knob on.
- Restoring a task relaunches it from its base intent: an adb `am start` with an
  action, sent to the main activity, gets replayed (it booted the VM after an
  app update). Scripted actions go to `ControlActivity`, which has no history.
- With the phone locked, an activity started over adb is never laid out, so a
  TerminalView never sizes its session, and nothing on screen shows the app.
  `pocketnix control` (debug builds' `ControlProvider`; how to use it:
  `.agents/skills/pocketnix-control/SKILL.md`) opens tabs, types into them and
  reads back their transcripts and the GUI state.
- GrapheneOS refuses perf events for app processes, from adb shell and under
  `run-as` alike: simpleperf can't profile the app (`--app` waits forever for
  its process). Per-thread `/proc` stat is what there is.

## Traps (verified on the desktop)

- A hidden app doesn't redraw tabs (`Tabs.shown`): anything that inspects
  the view rather than the transcript sees stale output.
- An agent push with a top-level `"id"` never reaches its feature's handler: the
  app's `ControlChannel` and the Go client take it for a late answer to a
  request. Name event ids otherwise (notify uses `notification`).
