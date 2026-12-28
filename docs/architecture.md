# Architecture

## Pieces

```mermaid
flowchart TB
  subgraph phone[Android]
    subgraph app[pocketnix app process]
      ui[terminal, launcher, windows]
      engine[AVF engine]
      fwd[port forwards]
      prov[provision provider]
    end
    virtmgr[virtmgr / crosvm]
    android[notifications, clipboard,<br/>share sheet, Files, SAF]
  end
  subgraph guest[NixOS guest]
    agent[pocketnix-agent<br/>root, vsock]
    guestcli[pocketnix-guest<br/>xdg-open, notifyd, portal,<br/>clipboard bridge]
    comp[pocketnix-compositor<br/>user service]
    shells[tabs: $SHELL -l]
  end
  adb[pocketnix CLI<br/>on your machine] -- adb --> prov
  engine --> virtmgr --> guest
  ui -- vsock streams --> agent
  fwd -- forward streams --> agent
  agent --> shells
  guestcli -- /run/pocketnix/guest.sock --> agent
  agent -- gui stream, handed over --> comp
  comp -- guest.sock: frame buffers --> agent
  ui --- android
```

| Directory | What |
|---|---|
| `app/` | The Android app (Kotlin, Compose), with the other modules under "App modules" beside it. |
| `terminal-emulator/`, `terminal-view/` | Termux's terminal libraries, changed to run over a stream instead of a local subprocess. Each changed file says so ([Provenance](development.md#provenance)). |
| `go/` | One Go module: `pocketnix-agent` (guest), `pocketnix-guest` (guest-side CLI), `pocketnix` (host CLI, using `internal/control` for the adb control client and dump parsers), sharing `internal/protocol`; and `pocketnix-sandbox` (guest), which shares nothing with them, so that changing it rebuilds no image. |
| `compositor/` | The guest's Wayland compositor (Rust, Smithay, started from wprs). |
| `video/` | The guest's video bridge (Rust, x264): a headless desktop as an H.264 stream ([video protocol](video-protocol.md)). Also the encoder program the compositor runs for per-window video, as x264 is GPL and the compositor isn't, and `pocketnix-touch`, the system service that holds the desktop's touchscreen. |
| `rust/pocketnix-common/` | What the compositor and the video bridge share in Rust: socket activation and handover, framing and xkb helpers. |
| `nix/` | The NixOS modules, packages, VM tests and devshell. |
| `third-party/` | What the APK owes its dependencies: tables of its Maven and in-repo components, with their licence texts, and where third-party source in this repository comes from. `nix/third-party` holds the native side and QEMU's source archive. |

## App modules

The app is split into Gradle modules by feature, each feature owning one or
more of the agent's stream kinds on the app side, and each engine has one.

| Module | Holds |
|---|---|
| `:build-logic` | An included build of convention plugins: the shared `android {}` defaults, and the APK's third-party notices. |
| `:core` | The agent link and the constants generated from `nix/wire.nix`, `ControlChannel`, `VmState`, `VmEngine` and its capabilities, `ConsoleLog`, the `Feature`/`FeatureHost` API, the `Knob` type, guest records, `guard`, the app's visibility signal, `AppInfo`, `GuestRam` with its native part, and what several modules share of the Android app: its icon and name, the VM's and the guest's notification channels, the main activity's name, and `ForegroundKeeper`, the rules every foreground service keeps. |
| `:core-ui` | The theme, `BarKeys`, `ExtraKeysBar`, `ExtraKeys`/`FnKeys`, `MenuAction`, `PlanAsk`, shared chrome (`RevealGesture`, `BarGlyphs`, `WindowIcons`), and the drawing of features' UI contributions. |
| `:shell` | The generic window-strip shell engine: `ShellRoot`, `ShellUiState`, `StripStore`, `StripView`, `PagePool`, `StripTouchHandler` and `ShellHost`. |
| `:testing` | FakeAgent and the other JVM test fixtures. |
| `:engine-disk` | `DiskImage`, `DiskLock`, which says who may touch it across the app's processes, `Checkpoint`, a copy of it to go back to, whose every step a kill of the app may follow, `BootMenu` and `LocalVmLifecycle`, shared by the engines that boot a local disk. |
| `:engine-avf`, `:engine-remote`, `:engine-qemu` | One engine each: AVF, through reflection since the API is `@SystemApi`, all of it behind `AvfPlatform` so the lifecycle runs on a JVM, with its permissions, its `uses-feature` and its hidden-API prefixes; a remote agent, over SSH, or over plain TCP in debug builds; QEMU under TCG, as child processes of the app, on the same disk image as AVF. |
| `:feature-terminal`, `:feature-gui`, `:feature-forward`, `:feature-files`, `:feature-hostfs`, `:feature-host`, `:feature-audio`, `:feature-notify`, `:feature-managed` | One feature each, except that `:feature-files` also holds the clipboard's, with the consent a remote needs for it (`ClipboardConsent`). `:feature-terminal` holds two terminal engines, libghostty-vt's, which a tab opens on by default, and Termux's, which the `terminal.engine` knob brings back and which stands in where the library is missing, and `:feature-gui` the GUI backends (`GuiBackend`; the `gui.backend` knob picks). |
| `:app` | `AppFeatures` and `AppEngines` with the explicit lists of features and engines, `PocketnixApp` with the hidden-API exemption registry, `Vm` as a thin host, `ServiceKeeper`, `DebugDiagnostics`, `MainActivity` hosting the shell through `AppShellHost`, `SettingsDialog`, `AboutDialog` with `LicencesDialog`, `ControlActivity`, `ControlProvider`, `ProvisionProvider`, `VmService`, `VmHostService` and `MainKeepService` with the `vmproc` package, which run the local VM in a process of its own, `VmTileService`, `BootReceiver`, `JobRunner` with `GuestJobService`, which start the VM for the guest's jobs, `StopActivity`, and `GuestNotifications`, whose receiver is a component in the root package. |

- Feature modules and `:shell` depend on `:core` and `:core-ui`, never on each
  other; `:feature-terminal` also on the vendored terminal modules. Engine modules
  depend on `:core` and `:engine-disk` only. Any module may use `:testing` for
  its tests, and `:app` may depend on everything. External libraries are
  free. `checks.<system>.module-deps` enforces this, from its rules in
  `nix/module-deps.nix`.
- Package and component class names stay `dev.nickolaj.pocketnix.*` whatever
  module holds them, since they are wire names (`ControlActivity`, the
  tile, `BootReceiver`, `GuiWindowActivity` behind pinned shortcuts, the
  provider authorities). Each module's `namespace` is
  `dev.nickolaj.pocketnix.` plus the module's name with `-` read as `.`
  (`:core-ui` → `dev.nickolaj.pocketnix.core.ui`), since a hyphen is no valid
  package name; it names only the module's R and BuildConfig. A library's
  manifest therefore names its components in full, as `.Foo` would resolve
  against the namespace. Each package lives in one module, except where
  component names hold it there: `service`'s `SetupService` is
  `:feature-managed`'s, and `gui`'s `StopActivity` is `:app`'s, since it stops
  the VM through `Vm`. `:testing`'s fixtures sit in the packages they stand in
  for. `engine` is `:core`'s (`VmEngine`, `ConsoleLog`), and an
  engine module's package is below it, as its namespace is (`engine.avf`).
- An engine module reaches no feature module, so what it needs of one comes
  from `AppEngines`: `AvfEngine` takes `host.StorageBalloon`'s reserve as its
  `diskReserve`.
- Each library applies one convention plugin from
  `build-logic`, `pocketnix.android.library` or, with composables,
  `pocketnix.android.compose`; it holds the shared `android {}` defaults, so a
  module's build file has only its plugin, dependencies and what is its own. AGP's built-in Kotlin
  compiles a library with no Kotlin plugin. `build-logic` takes AGP and the
  compose plugin `compileOnly`, so their versions stay the catalog's. `:app`
  takes the same defaults from `pocketnix.android.application`.
- A module loads only its own native library, or one below it: `GuestRam`'s
  native half, its gather of a PAGES commit included, is `libpocketnix_core`,
  so the GUI's library holds no guest RAM.
- R is non-transitive: a resource goes through the R of the module declaring
  it, so shared ones (the launcher icon, `app_name`) live in the lowest module
  using them. A library's BuildConfig has no `VERSION_NAME`, so the version
  reaches features through `AppInfo`, which `:app` fills in.
- `:testing` may depend on `:core` with `api` while `:core`'s own tests use
  it, and exports the real `org.json`, since android.jar's is a stub on the
  JVM.
- `:app` lists its features and engines in code, with no ServiceLoader or
  reflection, since R8 shrinks release builds.

## How a feature registers

A feature's name is an entry in `nix/wire.nix`'s `features`, which both sides
use (`nix run .#wire` renders it), and nothing finds a feature by scanning: the
agent and the app each list theirs.

- In the agent, a `Feature` in `go/internal/agent`, whose doc says what it can
  hold, goes in `Server.registerFeatures`. A key registered twice panics at
  startup. The agent's features map is what's registered, less the GUI backends
  the guest didn't install (`backendFeatures`), so a feature a build can't serve
  stays out of it by not being registered (`go/AGENTS.md`'s `remote` tag).
- In the app, a class implementing `core.Feature`, whose doc states when it's
  attached and detached, goes in `AppFeatures.list`, in attach order. Features
  can't reach each other, so what one needs of another is wired in
  `AppFeatures`. The app's features map isn't built from that list:
  `Protocol.FEATURES` is written by hand, and a feature goes there once the app
  has its side of it.
- Pushes: `Feature.events` holds a handler per push type. `core.Features`
  refuses two handlers for one type, and drops a push for a feature that isn't
  attached.
- Knobs: a knob on `Feature.knobs` joins the app's own in `KnobRegistry.all`,
  which `ControlActivity`'s extras and `pocketnix control knob` go by, so
  declaring it gives it both, unless it declares no extra. The settings and a host's page work differently:
  `Vm.settingsRows` combines `KnobRegistry.rows` with rows whose knobs are made
  at run time. A knob shows there only with a row, in its `SettingsSection`, and where the
  row is of use at that `SettingsPlace`. A `Visibility.When` decides on a `VisibilityContext`. Its features map
  is the last one seen from that guest, which lets a stopped guest's knobs be
  set, and is null when there is none to go by; what null means is the
  predicate's to decide.
- UI: `Feature.ui` (`core.FeatureUi`) contributes to the main screen, which
  draws the union. No contributor can state its place among the others', so
  `mainUiOrder` in `:app` holds it. The main screen is `ShellRoot` (in `:shell`),
  a strip of the `FeatureUi.windows`; their order is `StripStore`'s, as it
  follows where each window came from and is kept for each guest. Features ask
  the strip to focus a window via `FeatureUi.focusRequests`; `WindowEntry.setFullscreen`,
  `WindowEntry.setOnMonitor` and `MenuEntry.appWide` let `:shell` handle fullscreen
  toggles, moves to a monitor and app-wide menu entries without knowing feature types.
  A window outside the main screen offers its keys to the shell's shortcuts through
  `FeatureHost.shellKey`, as one on a monitor does.
- A guest window on a monitor is still a page of the strip. `GuiSession`'s `MonitorDock` owns
  what's on the monitor (`MonitorWindow`, in the presentation of an `AndroidMonitorScreen`), and
  the page (`PadPage`) only shows its trackpad. So the window outlives its page and the
  shell's activity, though not the activity's task.
- Stats: a feature may override `Feature.stats` to expose debug metrics under
  its id in `DebugDiagnostics.debugStats` (`ControlProvider /stats`).
- What a feature keeps of the active guest beyond its link follows a switch
  through `core.GuestScoped`.
- Activities and providers in a feature module reach their feature through the
  application, `(applicationContext as FeatureHost).feature<T>()`. A screen
  that shows or needs the running guest uses `core.GuestLifecycle`, which the
  application also implements.
- A module's hidden-API prefixes go in `hiddenApis`, in `PocketnixApp`, which
  applies the whole list before any provider runs.
- A new module goes in `settings.gradle.kts` and `:app`'s dependencies, with one
  convention plugin ([Test](development.md#test)). A
  `feature-` or `engine-` name already has its rule in `nix/module-deps.nix`.

An engine registers the same way, in `AppEngines`, implementing `VmEngine` in
`:core`: `EngineInfo` holds what it can do and what it needs of the phone, and
`AppEngines.available` is what a `VisibilityContext` sees of the phone.

## The agent link

- The app always dials; an AVF guest can't dial the app. The agent listens on
  vsock and admits only the host (CID 2).
- Every connection opens with the app's Hello naming a stream kind; the agent
  answers with its own Hello or an Error. Versions are negotiated there, so
  the app and the module may drift a little.

- Each job gets a stream of its own: one `control` stream (newline-delimited
  JSON: config, requests, events pushed by the guest), one `pty` stream per
  tab, one per forwarded connection or file operation, one per shared folder,
  one for the guest's sound, and the compositor's
  ([GUI protocol](gui-protocol.md)). An app on another guest opens only a `watch`
  stream ([Guests](#guests)), which speaks as `control` does. It's a kind of its
  own, as an older agent refuses a kind it doesn't know, where it would ignore a
  field in a control Hello and send the watcher everything. The kinds are the `streams` in
  `nix/wire.nix`, rendered as `go/internal/protocol`'s `Stream*` constants.
- A vsock stream carries about 110 MB/s on a phone, far short of full-screen
  frames at display rate. So the app makes the memory the guest runs on, and
  big frames cross as the addresses of the guest pages holding them (the GUI
  protocol's Guest RAM); the stream carries only the page lists.

- A tab needs nothing from the control stream, so a stuck control channel
  doesn't freeze terminals.
- A tab's session outlives its lost pty stream: the agent keeps it running
  and keeps its latest output. When the control link returns, each dropped tab
  reattaches by itself, also one whose old stream ends only after that, and
  continues its terminal from the bytes it has read,
  and a live session no tab shows (after an app restart) gets a tab that starts
  from a reset and replays the output the agent kept; the agent's `sessions`
  request lists them. A tab whose session the agent lost ends; if none runs then, the shell used
  last starts again in its tab, below the old text. Closing a tab says so on the
  stream (`FrameClose`), and the agent hangs the session up. With a peer below
  `TerminalReattachVersion`, any end of the stream hangs it up.
- The app pings a quiet control stream and drops one that stays silent, so a
  hung guest shows as "agent absent", never as running.
- Both Hellos carry a features map, the sender's feature names and the
  version of each it serves; a Hello without one is a legacy peer's. Errors
  carry a stable `code` beside their text, and receivers match the code.
  Both are additive, so the protocol version stays.
- The agent serves each stream kind, control request and guest request
  through a registry of features (`Feature` in `go/internal/agent`), which
  also builds its features map.
- A stream kind can be served out of process. Past the listener's admission
  (only the host), the agent reads the app's Hello and negotiates the version,
  then dials the backend's socket and sends the Hello's JSON line, carrying
  the negotiated version, together with the connection's descriptor in one
  SCM_RIGHTS message; the backend answers the Hello itself.
  A backend's socket admits only root and the backend's own uid, by peer
  credentials (on a remote, in tests and under dev-agent the agent runs as
  that same user), and a backend that is down gets the app an `unavailable`
  error. Core features stay inside the agent, since tabs are its children
  and an agent restart ends them; heavy or experimental backends run as
  their own processes. `gui` is served this way, by the compositor, and
  `video` by the video bridge.
- On a remote the agent listens on a unix socket instead, in a directory only
  its user can enter; ssh is what carries the app there. A unix listener admits
  only root and the agent's own uid by peer credentials, as vsock's admits only
  the host, and it refuses a path another agent still serves.
- Guest programs reach the agent on `/run/pocketnix/guest.sock`, which admits
  root and the session user by peer credentials. Requests can pass file
  descriptors, so the root agent never opens a path on a user's behalf. The
  compositor asks there for frame buffers: memory the agent pins in guest
  RAM and hands back as a memfd ([Guest RAM](gui-protocol.md#guest-ram)).

## The module owns the guest's contract

- Kernel: Google's prebuilt AVF guest kernel. Stock nixpkgs kernels corrupt
  virtio-blk reads under pKVM.
- Image: a repart raw disk (ESP and ext4 root); u-boot loads systemd-boot.
  First boot registers the store and grows the root.
- The app makes the image file as large as the phone's storage. It's
  sparse, the agent caps the root's free space at the phone's (the storage
  balloon), and the root's `discard` mount and trims hand freed blocks back.
- The agent's config is a JSON file the module writes. A switch reloads the
  agent with SIGHUP instead of restarting it: tabs are its children, and a
  switch usually runs in one.
- Tabs run as `pocketnix.guest.user` with credentials the agent switches
  itself (no PAM). Lingering gives them a user manager and session bus.

## VM lifecycle

```mermaid
stateDiagram-v2
  [*] --> Stopped
  Stopped --> Booting: Start (app, tile, phone boot, job)
  Booting --> Running: agent connects
  Booting --> BootMenu: agent late, user restarts with menu
  BootMenu --> Booting
  Running --> Stopping: Stop (agent runs poweroff)
  Stopping --> Stopped: guest down, or hard stop after a timeout
  Running --> Booting: guest reboot
  Running --> Stopped: guest poweroff, or the process that started the VM dies
```

- The local VM is tied to the process that started it: virtmgr ends a VM when
  its client's socket closes, QEMU is that process's child, and either shares
  its cgroup, so Android's memory limit on the process counts the guest's RAM. A
  foreground service keeps the process alive.
- That process is the app's own, unless the debug-only knob `vmProcess` is on:
  then each VM starts in a process of its own (`:vm`), and a crash of the app
  isn't the guest's power-off. Android starts the app's process again, which
  takes the running VM up and gets its tabs back as after any lost link.
  `VmHost` runs the engine there, and `HostedEngine` stands in for it here, so
  nothing else knows which it is. The agent's streams and the guest RAM cross as
  descriptors, so neither costs a copy. The process ends after each VM.
- `DiskLock` decides who may use the disk, not the knob. A VM holds it until
  it's known to have ended, which can be after Stopped shows. An app process that
  finds another holding it for an engine takes that one's VM up, whatever the
  knob says, and shows Starting until it has answered. A holder it can't
  name is neither taken up nor taken for none: a start fails.
- While the app works on the disk of a VM it stopped for that
  (`ActiveGuest.holdDisk`, for a checkpoint), starts wait, switches are refused
  and the app's own service stays. A copy claims the disk through `DiskLock` and
  gives it back before the VM starts; going back to a checkpoint only renames,
  so a VM still ending writes to the file that's gone.
- No wake lock unless the guest holds a logind inhibitor or a job runs.
- A job the guest declares ([Jobs](configuration.md#jobs)) starts the local VM from a
  dead process: `GuestJobService` wakes the app, and `JobRunner` boots the VM, has the agent
  run the unit and powers the VM off. It holds the foreground service and the wake lock from
  before the boot until the VM is down, as a phone that sleeps in between leaves the VM on
  until morning. Each step is on disk before it's taken: a process that
  finds a run in its records finishes it in a VM that outlived the last one, and otherwise tells
  that it was cut off. It never starts that run again, as a job that brings the app down would
  do so all night. A VM it booted is the user's for good once they use it.
- The app reports the phone's state (`HostState` in `go/internal/protocol`)
  on connect and on changes, debounced but for the theme. It belongs to the stream that
  sent it: without an app the guest is offline and on battery.

## Guests

- The app keeps a list of guests: the local VM and any number of remotes
  (`core.GuestRecord`, stored by `core.GuestStore` in `filesDir/guests.json`).
  One guest is focused at a time (what the shell shows, and what the clipboard
  acts on), while each guest the user switched to or started keeps
  its own live `GuestSession` (`ControlChannel`, tabs, windows, port forwards,
  shared folders, and notifications) until explicitly disconnected or stopped.
  The Quick Settings tile stands for the local VM once that is set up, else for the
  focused guest; it and the service's notification stop a guest by its id.
- Watched guests: a remote the user opted in (`GuestRecord.Remote.watch`) keeps a
  `watch` stream whenever it doesn't have a live session (`Watches`). It carries the
  machine's notifications and questions, their answers, and the names of its
  terminal sessions when the app asks. Both ends hold to that: the agent keeps
  watchers apart from the streams its other features push to, and the app reads
  nothing else, as the machine may lie. A watching phone never counts as a connected
  app, and nothing on the stream can change which guest is focused. A watch goes by
  the host key a normal connection pinned and never asks about one. The foreground
  service stays for it with every guest stopped, and a process started for a tile or
  a broadcast opens none: watches begin once the app is on screen or a guest is up.
  A machine just disconnected, or whose connect failed, rests first, so that Disconnect
  dials nothing and no machine is dialed for a session and a watch at once.
- The local guest's preference files and paths have the names they had before
  there were records, and a remote's are named after its id. The local guest's
  names come from its id alone, so a list that's missing or unreadable only
  costs the remotes their entries: the store keeps it aside and starts over.
  An older app ignores the list. A stored id goes into file names, so the store
  refuses one that isn't safe as a file name.
- Switching changes which `GuestSession` is focused without closing the previous
  guest's streams, so its tabs, windows, port forwards and notifications stay
  live in the background. Disconnecting a remote closes only the app's streams
  while leaving its agent sessions running, so reconnecting gives each session
  a tab again, under its agent id, replaying the output the agent kept; a close
  the app owes an agent it couldn't reach waits for that guest's next attach.
  Only the local VM holds guest RAM, takes Android's memory limit and boots with
  the phone. The foreground service stays while the local VM, any connected
  remote, or any watched remote is up, or leaves the local VM to its own
  process's service where it has one.
- What Android keeps for the app has to fit several guests:
  - Shortcuts: a pin is its guest's for good. A remote's id and intent name it,
    and the local guest's are as they were, so an old pin means the local guest.
    Launching another guest's app switches to that guest without ending the
    previous guest's sessions.
  - Documents: `GuestDocumentsProvider` exposes one root per connected guest
    (`"guest"` for the local guest, `"guest:<id>"` for remotes), and the focused
    guest's while none is. Each document id
    names its guest and routes to that guest's `FilesFeature`, so a grant kept
    for one guest never reaches another.
  - Share: `ShareActivity` shares directly when one guest is connected and asks
    which connected guest to share to when several are connected.
  - Port forwards: `PortRegistry` tracks phone-side ports across all connected
    guests. Auto-picked ports skip ports held by another guest or named in an offer,
    and explicit bind conflicts name the holding guest. `OfferNotifications` shows the offers of all
    guests in one notification, and each answer goes to the guest it names.
  - A SAF tree permission is released only when no guest's list names the URI.
  - Notification channels are shared. `NotifyFeature` serves every connected
    guest alongside watched remotes. A notification carries its guest: a
    remote's tag names it, so another guest's same id can't replace it. Tapping
    a background guest's notification switches to that guest; tapping a question
    opens it instead. An answer goes to its guest, over its session link or
    watch, and is dropped with a notice when there is neither. A pick or save
    notice routes to its guest's `FilesFeature`.
    A question leaves with its guest's link, unless a watch is to take over, and
    returns with the next link while it's open.

## Integrations

The agent can't dial the app, so anything the guest starts is an event on
the control stream, answered by streams the app opens carrying the event's
ref. With no app connected, which means no `control` stream, a request fails
instead of queueing. Only notifications and questions also go to a watching app.

`JobRunner` has a `control` stream of its own beside the app's, as a job may run while the app
is on another guest. Its Hello names only the features it serves, so the agent asks it no
questions. It counts as an app all the same: while it's the only one, a pick waits for
its limit and a plain notification goes nowhere. It sends the phone's state only while the local
guest isn't the active one, since that state ends with the stream that sent it last.

- Notifications: `pocketnix-guest notifyd` is `org.freedesktop.Notifications`
  on the session bus. The agent assigns ids, so a replacement keeps its
  Android notification across a notifyd restart. Urgency picks the channel.
  Actions and dismissals come back over one long-lived `subscribe`
  connection.
- Questions: `pocketnix-guest ask` posts a notification and waits for its answer.
  The agent owns the open ones and pushes them whole, on connect and on every
  change, so a question that ended while the link was down leaves the phone when
  it returns, and one whose answer was lost is posted again. A question lives as
  long as its program's connection to the agent: only the agent sees a killed
  program, and nobody should answer one that's gone. A choice may need the phone's
  unlock, which an older app wouldn't ask for, so only an app that does is asked.
  Such a question never pops up: a pop-up has the buttons beside one line of the text.
  Questions have their own range of ids, so an ordinary notification can't
  replace one and claim its buttons. Each agent starts at a random id to
  avoid reusing one still in the shade after a restart.
- Clipboard: a guest copy sets Android's. Android only lets an app read the
  clipboard while focused, so the app sends it on focus for a local guest, and
  for a remote only if the user opted that machine in. That consent names the
  machine's address, user and host key, so a change of any needs a new one. Explicit
  paste into a tab doesn't require sharing. A clip seen before the agent is up waits in memory
  for it, unless it's marked sensitive.
  Types other than text are lazy both ways: only the MIME types cross until a
  paste asks for the bytes. Wayland apps' selection is bridged by
  `pocketnix-guest clipboard`, which copies theirs out like any guest copy and
  takes Android's from a `subscribe-clipboard` connection. A password
  manager's copy stays marked sensitive on either side (Android's
  `EXTRA_IS_SENSITIVE`, Wayland's `x-kde-passwordManagerHint`), and the
  bridge never offers a guest's back to Wayland. A clip marked sensitive
  doesn't cross to a guest off the phone by itself, as text, types or bytes;
  the mark is the copying app's choice, so it won't protect an unmarked secret
  on a machine opted in to sharing. Only the focused guest reads or overwrites
  Android's clipboard (`ClipboardFeature.isFocused`), and what a guest saw of
  the clipboard clears when focus leaves it or when it finds it empty.
- File provider: a `DocumentsProvider` over `files.root`. Reads are ranged
  over one stream per open descriptor. Writes go to a temporary file beside
  the target, which the writer's close fsyncs and renames over it, so readers
  see the old file or the new one and a dropped stream discards the write.
- Shared folders: FUSE, since the guest kernel has no 9p and AVF's virtiofs
  isn't open to third-party VMs. The app keeps `hostfs` streams open per
  folder and answers file operations from `DocumentsContract`. Entries and
  attributes are cached briefly, as SAF listing is slow. A rename over a file
  deletes it first; moves need the provider's `moveDocument`, else EXDEV.
- Pick and save: they wait on the user, up to a time limit, and land files
  like shares. The FileChooser portal is built on them.
- Open and share from the background become a notification to tap, as
  Android won't start an activity then.

## Security boundaries

- Only the app reaches an agent endpoint: on the phone, its process and its
  children, through sockets in app-private storage; on a remote, the user's own
  0700 runtime directory, reached over SSH. Port forwards bind `127.0.0.1`
  unless a forward sets `lan = true`.
- Forward offers come only from the session user's listeners, and an allowed
  one binds `127.0.0.1` unless `forwardOffers.lan` is set. The agent splices a
  port the module doesn't forward only while the session user alone listens
  on it.
- The provision provider admits only the adb shell user.
- Paths the root agent opens for the user (history, the share directory, the
  file provider root) go through an `os.Root`: no path or symlink leaves them.
- Shared-folder mounts admit only the session user, not even root.
- No user may open `/dev/uinput`, which makes any input device. The video
  desktop's touchscreen belongs to `pocketnix-touch`, a sandboxed system
  service: it makes one device with touch capabilities only, never hands
  out its descriptor, and takes contacts only from the session user, in a
  fixed format it validates, closing the connection on anything else. The
  group that opens `/dev/uinput` is the helper's own, never one a user held.
  The session user may open the device's event node and write there
  itself: what bounds it is the device's capabilities (touch, nothing else),
  not the helper's validation, which keeps the bridge's messages well-formed.
- `provision` pins the release signing certificate and refuses a downloaded
  APK signed by anyone else. A signature change would force an uninstall,
  which deletes the disk.
- `pocketnix-sandbox` is no boundary against hostile code: it guards against
  mistakes, on the guest's kernel and as the session user. The agent admits
  that user by uid, so what keeps a sandboxed command from the agent is its
  mount namespace, which has no `guest.sock`, and its seccomp filter, which has
  no vsock.
- The build-host user can only build its guest's pinned installable.
- `gpu.enable` hands the phone's gfxstream decoder and GPU driver, outside
  the VM, the command streams of every guest user that can open the render
  node, which systemd's rules open to all: a larger escape surface than the
  2D device.

## Design rules

- The VM is cattle: it rebuilds from the flake and a cache. A managed guest's
  flake is the app's selections, which the app keeps, so a fresh disk rebuilds
  to the same selections; its `configuration.nix` is user state
  ([A managed guest](updates.md#a-managed-guest)). Back up user state from
  inside the guest.
- Only a managed guest evaluates on the phone, under a CPU quota, and nothing
  compiles there unless the user says yes. Every other guest's updates arrive
  built ([Updates](updates.md)).
- Setup is either the first-run screen's one form (a managed guest from the
  release's base image) or `provision` (your own flake). An AVF guest's permissions
  need adb once either way, since only the shell user can grant them. A phone
  without AVF runs the same disk under QEMU, whatever the local record names,
  and needs neither: the first-run form alone.
- What changes with the system lives in the module and applies live; what
  must exist before boot, or only the phone knows, lives in the app.
  The exceptions are `pocketnix.guest.gpu.enable`, `gui.enable` and `jobs`, by choice:
  the GPU, and the RAM the app maps for a GUI's frames, go with the system that
  uses them, so the app keeps the last config's answers and goes by them from
  the VM's next start. So it does with `jobs`, which say when that start is.
