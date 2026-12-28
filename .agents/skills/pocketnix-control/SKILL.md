---
name: pocketnix-control
description: Drive pocketnix's debug app on a connected phone or emulator over adb without looking at the screen — open terminal tabs, type commands into the guest, wait for their output, and read the VM's state, tab transcripts and GUI windows. Use when checking a change in the real app on a device, running a command in the guest through a tab, or inspecting what the app shows while the phone is locked.
---

# Driving the app with `pocketnix control`

Debug builds (`dev.nickolaj.pocketnix.debug`) carry a `ControlProvider` that
only the adb shell may call. `pocketnix control` wraps it. Nothing needs the
screen, so all of this works with the phone locked, where activities never
lay out and the UI shows you nothing.

A phone's debug app may hold a working VM: don't open tabs or type there
unless the user asked for it.

## Running it

Inside `nix develop`, which puts `adb` and this checkout's `pocketnix` on
PATH (rebuilt from source on each run):

```bash
pocketnix control <command> …
```

Add `--serial <serial>` before the command when more than one device is
attached (`adb devices`). `pocketnix control -h` lists the commands.

## Commands

| command | does |
|---|---|
| `dump [--tab <id>] [--lines <n>]` | Prints the VM state (`state=… phase=… link=… host=…`), the guests, the process the local VM runs in or would (`vm process=<own\|app>`: its own with the `vmProcess` knob on), one `watch <id> state=<active\|waiting\|connecting\|up\|unreachable\|too-old\|failed>` line for each remote that's to be watched, with a `reason=` last where there is one, the local disk's checkpoint (`checkpoint taken=<ms\|null> allocated=<bytes\|null> work=<none\|…> settled=<bool> failure=…`), the guest's jobs (`jobs allowed=<bool> running=<name\|none> next=<name>@<time>,…`: whether Android lets the app start the VM by itself, the job it runs now and when each may next run), the app's SSH key (`ssh key=<keystore-ed25519\|keystore-ecdsa-p256\|none> fingerprint=…`), the terminal's colours (`theme background=#rrggbb source=<default\|saved\|module>`: `saved` is the last module theme, applied before the agent answers), what the last launch gave the VM and the guest sound's stream (`engine gpu=<gfxstream\|2d\|none> gpuAsked=… gpuRefused=… guestRam=… virtioSnd=… audio=<off\|dialing\|streaming\|refused>`, with `engine launched=none` before a launch and on the TCP backend), `guest reboots=<n>` for the guest reboots the app has booted again in this process, the shell's strip (`shell host=… held=<bool> columns=<n> unseen=<n> focus=<id\|launcher>`), then each feature's lines in the app's feature order (`forwards listening=… failing=<n>`, `hostfs folders=<n> error=…`, `files <up\|down>`, the managed guest's `setup=… managed=<flake\|null>` and, once the agent reports updates, its `updates …` lines), then the updates log's last lines as `\|log\| <line>`, then each tab as `tab <id> <kind> '<title>' running=<bool>` followed by its last lines as `\|<id>\| <line>`, then `gui …` lines for the GUI connection and each window. `--tab` limits it to one tab and leaves out the GUI. |
| `tab [--profile <name>] [--timeout <dur>] [<text>]` | Waits for the agent, opens a terminal tab, types `<text>` and Enter, and prints the new tab's id. |
| `type --tab <id> <text>` | Types `<text>` and Enter into an open tab. |
| `wait --tab <id> [--timeout <dur>] [--lines <n>] <regexp>` | Polls the tab until one of its transcript lines matches, then prints the tab's dump. Exits 1 with the last dump if nothing matches in time. |
| `menu --tab <id> [<label>…]` | Lists the tab's context menu (the one a selection's More… and a right-click open) as `<label><TAB><enabled\|disabled>` lines, or the page a path of labels leads to (`menu --tab 1 "Open link…"`). A path ending at an action runs it: `menu --tab 1 "Open link…" https://example.org`, `menu --tab 1 "Reset and clear"` ("Reset terminal" on the Termux engine). Open link… lists a disabled "No links" without any. Previous prompt and Next prompt are listed only while the screen shows that tab on the ghostty engine. Open link…'s entries are labelled as shown, so a long URL's label is shortened in the middle. |
| `menu --window <id> [<label>…]` | The same for the terminal's own entries in the bar's menu, without Commands, Compose and Close (use `close`): `menu --window 2 "New terminal"`, which has the profile's name after it in a terminal of another than the default (`"New terminal (claude)"`), or `menu --window 2 More "Share transcript"`. Rename…, behind More, opens a dialog, so it answers an error here: use `rename`. |
| `menu --main [<label>…]` | The same for the entries of the host in front, which on the screen are on its page (⋮, then its name), some under another label, and Hosts and Settings: `menu --main Desktop` opens a video guest's desktop (`knob gui.backend video` picks that backend). `menu --main "Reopen ended tabs"` is for scripts alone, as the screen has that in the list of pages (**Start all again**): it starts every ended terminal again, and those that lost their stream. Entries that open a dialog or ask first answer an error. |
| `links --tab <id>` | Prints the tab's Open link… list, one full URL per line, newest first. |
| `rename --tab <id> <title>` | Gives a terminal tab its own title, which `dump` and the notifications show; `""` goes back to the shell's title. |
| `reopen --tab <id>` | Starts an ended terminal tab again, keeping its id, place and title. A tab whose stream was lost (`drop`, a link drop) gets its session back if the agent kept it, its transcript rebuilt from the output the agent kept; any other starts a new session below its old text, except that a full-screen program's last screen goes. The strip goes to it. |
| `drop` | Ends every terminal tab's stream as a lost link does, leaving the app and the guest running: the tabs show the lost connection, and the agent keeps their sessions for `reopen`. |
| `select --tab <id> <r0> <c0> <r1> <c1>` | Shows the tab and selects those cells, inclusive, in its view, as dragging the handles would, then takes the selection's Copy: it prints them, and they're on the phone's clipboard. Rows count from the first on screen, and scrollback's are negative (`select --tab 1 -- -3 0 -3 4`). A row that isn't there is an error, and so is a screen that doesn't show the tab in time, so it doesn't work on a locked phone. |
| `paste --tab <id>` | Shows the tab and pastes the phone's clipboard into it, as a selection's Paste does. Android lets only the app in the foreground read the clipboard, so otherwise this answers an error. |
| `shell` | Prints the shell's strip as one line of JSON: where the focus is, and its columns from left to right with their windows (`stripJson` in `ControlProvider.kt` says what each field means). |
| `shell-go <id>\|launcher\|next\|previous` | Moves the strip's focus as a person would: to the window with that `id` in `shell`'s JSON (a terminal's is its tab id, a guest window's isn't its number in `gui window <n>`), to the launcher, or one page right or left. An error without such a window. |
| `offers` | Prints the port forward offers of this guest boot, one `port=<guest> state=<offered\|dismissed\|allowed> phone=<port\|->` line per guest port the agent reported (`forwardOffers` must be on). An allowed port stays listed through the grace period after its listener goes, then drops out. |
| `offer <port> allow\|dismiss` | Answers an offer as its notification's buttons do. `allow` returns once the phone port listens, and fails with the reason when it couldn't. |
| `stats` | Prints the GUI link's counters and latency histograms, with the last launch's `guestRam` and `gpu`, and under `terminal` whether the screen is shown and each tab's engine and counters (`TerminalCounters`), as one line of JSON (what `pocketnix bench` samples). On the video backend, the counter `videoDecoded` and the histogram `videoDecode` are decoded frames and their decode latency. With `gui.videoEncoding` on, the per-window video counters `videoCommits`, `videoFallbacks`, `videoCommitsDropped` and `videoPictures` count what the app decoded and what it fell back from (`GuiStats` and `WindowVideo` say what each counts). |
| `knob [<id> [<value>]]` | Without arguments, lists the knobs this build shows as `<id>=<value><TAB><type> <scope> <visibility>`, which the app reports itself (`KnobRegistry.all`). With an id, prints its value. With a value, sets it: a before-boot knob that changes on a running VM stops it, sets the value and starts it; a stopped VM stays stopped, and the same value does nothing. An unknown id or a value the knob doesn't take fails before anything changes. |
| `logcat [--follow]` | Prints the log (main, system, crash and events buffers) of every process running as the app's uid, so it keeps lines from before a crash or restart, with the other uids' lines that name the app. `--follow` streams it. Works on release builds too (`--package`). |
| `lift-limit [--restore]` | Takes the app out of Android's memory limit until the phone reboots (`docs/development.md`, "Android's memory limit"). Works on release builds too. |

`tab` and `type` take `--no-enter` to type without pressing Enter. Tab 0 is
the hvc0 console: it always exists and shows boot and login output.

## Running a command and reading its result

A tab runs the guest user's login shell, which may not be sh (phone-vm's is
fish, which rejects `$((…))` and `$?`). Wrap commands in `sh -c '…'`
so they mean the same everywhere.

The typed command line stays in the transcript, so a pattern that also
matches the command would match right away. Wait for a marker that only the
output contains, built by the shell:

```bash
id=$(pocketnix control tab)
pocketnix control type --tab "$id" "sh -c 'systemctl is-system-running; echo status-\$?'"
pocketnix control wait --tab "$id" --lines 80 '^status-[0-9]+$'
```

Here the command line shows `status-$?` and only the output shows
`status-0`. `wait` prints the transcript, and the lines just above the
marker are the output. For long output, raise `--lines`, or redirect it to a
file in the guest and `cat` just the part you need.

Typing goes into whatever is on the shell's command line. fish keeps a
command it rejected there, and `--no-enter` leaves text behind, so the next
`type` adds to it. When a tab's line is in an unknown state, open a new tab.

## Reading the state

- A tab's `running=false` means its session ended (shell exited, agent gone). When an agent comes
  back without its sessions and no tab runs, the shell used last starts again in its tab, below the
  old text, so its lines there may be from before.
- On the state line, `phase=` is what the app's status surfaces show
  (`VmPhase`, from `state=`, `link=` and the app's own flags): wait for
  `phase=Running` rather than reading `state=` and `link=` apart.
- On the state line, `link=` is the agent control channel. `tab` waits until
  it is up, so it fails with "the agent wasn't up within …" while the VM is
  still booting or stopped.
- The `gui connected=… ready=…` line and the `gui window …` lines show what
  the app knows about guest windows: title, app, size, scale and surfaces.
  Use them to check GUI changes without screenshots.
- The `engine …` line says what the VM got, which may be less than it asked
  for: `gpu=` is what it runs with, `gpuAsked=` what the guest's config
  wants, and `gpuRefused=true` means a GPU launch failed, so the process's
  later starts go without. `pocketnix control logcat | grep -E 'VM running|GPU'`
  shows each launch and fallback with its `guestRam=`, so a crosvm death
  under the GPU and guest RAM together shows both.

## The shell

The main screen, "the shell", is one strip of pages: the terminals and guest windows, with the
launcher last. Where the focus is and where a window opened can be read without the screen:

```bash
pocketnix control shell | jq -c '.columns[].windows[]'
pocketnix control shell-go launcher
pocketnix control wait '^shell .* focus=launcher$'
```

`select`, `paste` and `reopen` take the strip to their tab too. A window with `live` false keeps
its place while it's away: its feature hasn't listed it yet, or it has a task of its own.

## The video backend and per-window video

- `pocketnix control knob gui.backend video` picks the video backend on a guest that
  offers both; `menu --main Desktop` opens it. On the desktop's `gui backend=video …`
  line, `touch=` is the bridge's answer: Touch mode reaches the desktop's clients only
  when it is true, and otherwise the app uses Pointer. It is false while the guest's
  `pocketnix-touch` helper can't be reached (`systemctl status pocketnix-touch`).
- `pocketnix control knob gui.videoEncoding true` (debug builds) offers per-window
  video to the compositor, which starts it only for a busy surface. Read the effect in
  `stats` (the app's four counters) and in the compositor's own, which `pocketnix bench`
  reads beside them.
- `pocketnix bench run --knob gui.backend=video <workload>` opens the desktop itself, and
  `bench report` adds a "per-window video" table when a run has the counters
  (`docs/development.md`, "Benchmarks"). On an emulator pass `--serial`; the video
  harness (`scripts/emulator/README.md`) sets one up with `pocketnix` ready in its
  `env.sh`.

## A managed guest

Setup, the app's rebuild and its package operations have no provider command: they are
`ControlActivity` actions over `adb shell am start` (`docs/development.md`,
"Scripted control"; knob extras are `KnobRegistry.all`'s, the rest are `ControlActivity`'s `EXTRA_*` constants).
Read their outcome from `dump`: `setup=` while a disk is set up, then the
`updates …` lines and their `|log|` lines for the rebuild or package
operation, which hold its error.

## A remote machine

`ControlActivity`'s `DEBUG_ADD_REMOTE` adds an ssh machine and goes to it, and
`DEBUG_GUEST` switches guests, with `local` as the phone's VM (`docs/development.md`,
"Scripted control"):

```bash
adb shell am start -n dev.nickolaj.pocketnix.debug/dev.nickolaj.pocketnix.ControlActivity \
  -a dev.nickolaj.pocketnix.action.DEBUG_ADD_REMOTE --es host <host> --es user <user> --ei port <port> --ez trust true
```

The machine first has to authorize the key in `run-as dev.nickolaj.pocketnix.debug cat files/ssh/id.pub`.
Read the outcome from `dump`: its first line, then `guests active=…`. On a remote the
console isn't on screen, though `dump` still lists tab 0.

`guest-watch` turns the watch of a remote on or off, as **Notifications while
disconnected** on its page does; the dump's `watch <id>` line then says how it's doing (`active` while the machine is
connected, `waiting` until the app has been on screen or a guest was up, for a moment after a
disconnect, and in front after a failed connect):

```bash
adb shell "content call --uri content://dev.nickolaj.pocketnix.debug.control --method guest-watch --arg <id> --extra on:b:true"
```

## Without the CLI

The provider can also be called directly. `adb shell` runs its arguments
through the phone's shell again, so quote the whole command and quote the
values inside it once more. `content` reads a backslash in an `--extra`
value as escaping the next character, and splits the binding at unescaped
colons, so the text goes over with `\\` for each backslash and `\:` for each
colon. `input` is typed exactly as it arrives, and `enter:b:true` presses
Enter after it.

```bash
adb shell "content read --uri 'content://dev.nickolaj.pocketnix.debug.control/dump?tab=1&lines=80'"
adb shell "content call --uri content://dev.nickolaj.pocketnix.debug.control --method tab --extra 'input:s:uname -a' --extra enter:b:true"
adb shell "content call --uri content://dev.nickolaj.pocketnix.debug.control --method type --arg 1 --extra 'input:s:date +%H\:%M' --extra enter:b:true"
```

`--method checkpoint --arg take|keep|discard|status` works on the local disk's checkpoint and
has no command in the CLI. It asks nothing, so a `discard` loses what the guest did since: never on a
phone's working VM. It answers the dump's `checkpoint` line at once, and the line says when the work is done.

A call answers `Result: Bundle[{…}]`, carrying an `error` key when it failed.
A failed dump reads `error: <message>`.

## Checking port forward offers

The offers of all hosts are also in one notification, readable over adb:
`adb shell dumpsys notification --noredact | grep -A3 forward-offer`. To
reach an allowed forward from the desktop, forward to its phone port:
`adb forward tcp:<local> tcp:<phone port>`. Against the dev agent (`nix run
.#dev-agent`), the guest is your desktop and its config leaves offers off:
pass it a second `--config` (the last one wins), a copy of its own with
`.forwardOffers = {"enable": true, "lan": false}`. Your desktop's listeners
are then offered.

## Checking what the app opened or shared

An open or a share starts another app's activity, which system_server logs
as `ActivityTaskManager: START u0 {act=… dat=…}`. That isn't the app's uid,
so read it with plain `adb logcat -d`, not `pocketnix control logcat`.

## Reading the app's log

`pocketnix control logcat` is the app's side: engine and VM state changes,
the agent link, and the stack trace when the app dies (which also kills the
VM). It also has the OS's lines that name the app: Android's limits and kills
(`MemoryLimiter`, `am_kill`, `am_proc_died`). Pipe it through `grep` for a tag
(`Vm`, `PortForwards`, …) rather than reading it all.

When something on the phone misbehaves, read this first, then the rest of the
working rule in `AGENTS.md`, before you run an experiment.

## When it fails

- `Error while accessing provider` / "Unknown authority": the installed app is
  a release build or predates the provider, or another package is installed
  (pass `--package`).
- "only adb may control the app": the caller isn't the adb shell.
- "debug builds only": a release build answered.
- Nothing typed shows up: check `running=` on the tab. Input goes to the
  session even when the tab isn't selected.
