package dev.nickolaj.pocketnix

import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.util.Log
import android.view.KeyEvent
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.GuestConfig
import dev.nickolaj.pocketnix.agent.WakeHolder
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.AppForeground
import dev.nickolaj.pocketnix.core.AppInfo
import dev.nickolaj.pocketnix.core.Banner
import dev.nickolaj.pocketnix.core.EngineCapabilities
import dev.nickolaj.pocketnix.core.Feature
import dev.nickolaj.pocketnix.core.Features
import dev.nickolaj.pocketnix.core.GuestLifecycle
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.GuestStore
import dev.nickolaj.pocketnix.core.Knob
import dev.nickolaj.pocketnix.core.NoFeatureUi
import dev.nickolaj.pocketnix.core.Requirement
import dev.nickolaj.pocketnix.core.Shell
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.WorkspaceSummary
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.engine.ConsoleLog
import dev.nickolaj.pocketnix.engine.VmEngine
import dev.nickolaj.pocketnix.engine.disk.AndroidDiskFs
import dev.nickolaj.pocketnix.engine.disk.BootMenu
import dev.nickolaj.pocketnix.engine.disk.Checkpoint
import dev.nickolaj.pocketnix.engine.disk.DiskFs
import dev.nickolaj.pocketnix.engine.disk.DiskImage
import dev.nickolaj.pocketnix.engine.disk.DiskLock
import dev.nickolaj.pocketnix.engine.remote.sshKeyLine
import dev.nickolaj.pocketnix.forward.OfferNotifications
import dev.nickolaj.pocketnix.forward.PortRegistry
import dev.nickolaj.pocketnix.gui.AppShortcuts
import dev.nickolaj.pocketnix.gui.Question
import dev.nickolaj.pocketnix.host.HostMonitor
import dev.nickolaj.pocketnix.hostfs.SharedFolders
import dev.nickolaj.pocketnix.managed.ManagedFeature
import dev.nickolaj.pocketnix.notify.NotifyFeature
import dev.nickolaj.pocketnix.service.GuestJobService
import dev.nickolaj.pocketnix.service.VmNotice
import dev.nickolaj.pocketnix.ui.MainUi
import dev.nickolaj.pocketnix.ui.shell.AppOpener
import dev.nickolaj.pocketnix.ui.shell.StripStore
import java.io.Closeable
import kotlin.reflect.KClass
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The app's guests ([active]), their concurrent per-host [GuestSession]s, and the
 * shared Android integrations. Owned by [PocketnixApp]; a foreground service keeps
 * the process alive while any guest that lives in it is up or a machine is watched
 * ([VmService]), and another a local VM in its own process ([VmHostService]).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Vm internal constructor(
    private val app: Context,
    /** Where everything of the VM's runs: the main thread in the app. */
    main: CoroutineDispatcher = Dispatchers.Main.immediate,
    /** The same thread, but never at once: see [StripStore]. */
    private val posted: CoroutineDispatcher = Dispatchers.Main,
    private val engines: AppEngines = AppEngines(app, BuildConfig.DEBUG),
    diskFs: DiskFs = AndroidDiskFs(app.filesDir),
    /** Starts a foreground service; throws where Android refuses it. */
    private val startKeeper: (Class<out Service>) -> Unit = { app.startForegroundService(Intent(app, it)) },
    /** How long [Watches] leaves a machine alone after its session. */
    watchRestMs: Long = Watches.REST_MS,
    /** The phone around the guest's jobs, given the local guest's name. */
    jobWorld: (guestName: () -> String) -> JobWorld = { name -> JobWorld(AndroidPhoneJobs(app, GuestJobService::class.java), HostMonitor(app), AndroidJobNotices(app, name)) }
) : GuestLifecycle,
    Closeable {
    // A failed coroutine logs instead of crashing the app, and with it the VM.
    private val scope = CoroutineScope(
        SupervisorJob() + main + CoroutineExceptionHandler { _, e -> Log.e(TAG, "coroutine failed", e) }
    )
    private val sshKeys = engines.sshKeys
    private val appInfo = AppInfo(BuildConfig.VERSION_NAME, BuildConfig.DEBUG)
    private val sharedPrefs = SharedKnobPrefs(app.getSharedPreferences(Settings.PREFS, Context.MODE_PRIVATE))
    private val prefs: (String) -> KnobPrefs = { name -> SharedKnobPrefs(app.getSharedPreferences(name, Context.MODE_PRIVATE)) }

    // The preference itself: a knob's value through Settings asks this what's visible.
    private val runnable: () -> Set<String> = { engines.runnable(sharedPrefs.debugSwitch(KnobRegistry.forceNoAvf, appInfo.debug)) }

    // Before anything that reads a guest's name of a preference or a file.
    private val guestStore = GuestStore(app.filesDir, AppEngines.DEFAULT_LOCAL) { legacyTcpSeed(sharedPrefs, appInfo.debug) }
    val settings = Settings(prefs, { guestStore.active.value }, KnobInputs(appInfo, runnable))
    val console = ConsoleLog()

    internal val guestNotifications = GuestNotifications(app, guestStore)
    private val sharedNotify = NotifyFeature(guestNotifications) { id -> (guestStore.find(id) as? GuestRecord.Remote)?.watch == true }
    private val portRegistry = PortRegistry()
    internal val offerNotices = OfferNotifications(app)
    private val sharedFolders = SharedFolders(app, { guestStore.active.value }, { guestStore.guests.value })

    private val sessionMap = LinkedHashMap<String, GuestSession>()
    private val _sessions = MutableStateFlow<Map<String, GuestSession>>(emptyMap())
    internal val sessions: StateFlow<Map<String, GuestSession>> = _sessions.asStateFlow()

    /** [GuestStatus.unset] of the local guest, as [readiness] sees it. */
    private val localUnset = MutableStateFlow(false)

    @Volatile
    private var screenShown = false

    private var activeShell: Shell? = null

    private val featureHost = object : AppFeatureHost {
        override val capabilities: StateFlow<EngineCapabilities> get() = active.capabilities
        override val connection: Connection get() = active.connection.value
        override fun connectionOf(guest: GuestRecord): Connection = active.connectionOf(guest.id) ?: active.connection.value
        override val checkpointAllocated: Long get() = checkpoints.state.value.taken?.allocated ?: 0L
        override val unattendedJob: Boolean get() = jobs.unattended
        override val disk: StateFlow<List<Requirement>> get() = appUi.disk

        override fun setupNote(): String? = appUi.setupNote()

        override fun connect(): Boolean = startIfReady().isEmpty()

        override fun reboot() = reboot(active.guest.value.id)
    }

    /** The active guest, what runs it, and starting, stopping, switching and removing guests. */
    val active: ActiveGuest = ActiveGuest(
        guestStore,
        { id -> engines.local(id, runnable()) { running -> running.adopt(settings.of(guestStore.local)::vm, console) } },
        engines::remote,
        settings,
        console,
        ControlChannel(scope, appInfo.helloName),
        scope,
        appInfo.debug,
        { features },
        AndroidGuestData(app, sharedFolders),
        ::startService,
        { localSession.parts.switchBlocker() },
        { memoryMb, besideRamMib -> diagnostics.warnMemoryLimit(memoryMb, besideRamMib) },
        { AppForeground.process.visible.value },
        DiskLock.claim(app, CHECKPOINT_HOLDER),
        mayBoot = { checkpoints.settle() },
        leavingLocal = { jobs.leavingLocal() },
        keepSessions = true,
        onGuestRemoved = ::onGuestRemoved,
        controlOf = { id -> sessionMap[id]?.control ?: localSession.control },
        onActiveChanged = ::syncCurrentSession,
        insteadOf = ::insteadOf
    )

    private fun ensureSession(record: GuestRecord): GuestSession {
        sessionMap[record.id]?.let { return it }
        val sessionConsole = if (record is GuestRecord.Local) console else ConsoleLog()
        val s = GuestSession(
            id = record.id,
            initialRecord = record,
            parentScope = scope,
            posted = posted,
            app = app,
            appInfo = appInfo,
            guestStore = guestStore,
            vmSettings = settings,
            prefs = prefs,
            console = sessionConsole,
            active = active,
            sharedNotify = sharedNotify,
            guestNotifications = guestNotifications,
            portRegistry = portRegistry,
            offerNotices = offerNotices,
            vmHost = featureHost,
            appVisible = { AppForeground.process.visible.value },
            startIfReady = { startIfReady(record.id) },
            onAgentUp = ::onSessionAgentUp,
            onLocalConfig = ::onLocalConfig,
            unset = if (record is GuestRecord.Local) localUnset else MutableStateFlow(false)
        )
        sessionMap[record.id] = s
        _sessions.value = sessionMap.toMap()
        return s
    }

    internal val localSession: GuestSession = ensureSession(guestStore.local)

    private val _currentSession = MutableStateFlow(ensureSession(guestStore.active.value))
    internal val currentSession: StateFlow<GuestSession> = _currentSession.asStateFlow()

    /** The focused guest's control channel. */
    val control: ControlChannel get() = _currentSession.value.control

    /** Reactive flow of the focused guest's control channel. */
    val controlFlow: StateFlow<ControlChannel> = _currentSession.map { it.control }.stateIn(scope, SharingStarted.Eagerly, _currentSession.value.control)

    /** Reactive flow of the focused guest's control link. */
    val link: StateFlow<ControlChannel.Link> = _currentSession.flatMapLatest { it.control.link }.stateIn(scope, SharingStarted.Eagerly, _currentSession.value.control.link.value)

    /** The focused guest's features. */
    val features: Features get() = _currentSession.value.features

    private val engineKnob = engineKnob(guestStore)

    /** Every knob this build has, for [settings]: [KnobRegistry.all] over the focused guest's features, whose knobs may be its session's own. */
    val knobs: List<Knob<*>> get() = KnobRegistry.all(_currentSession.value.parts.list, listOf(engineKnob))

    /** The rows of the settings and of the page of [s], in order; their knobs are as [knobs]. */
    internal fun settingsRows(s: GuestSession = _currentSession.value): List<KnobRow<*>> = listOf(KnobRow(s.parts.clipboardOptIn, "Send this phone's clipboard", toggle = true to false, remoteOnly = true)) +
        KnobRegistry.rows +
        KnobRow(engineKnob, "Engine of the VM", localOnly = true, section = SettingsSection.DEVELOPER, choiceLabels = ENGINE_LABELS)

    /** The copy of the local guest's disk to go back to. Here, as it finishes a discard cut short before anything can start the VM. */
    val checkpoints: Checkpoints = Checkpoints(active, Checkpoint(app.filesDir, diskFs), localSession.parts.managed, scope, ::checkpointBlocked, ::lostOnTheWay) { readiness.check() }
    val engine: StateFlow<VmEngine> get() = active.engine
    override val state: StateFlow<VmState> get() = active.state
    override val guests: StateFlow<List<GuestRecord>> get() = active.guests
    val stopping: StateFlow<Boolean> get() = active.stopping

    /**
     * Why nothing may take the local VM for off though it looks that way, or null. One in its own process that this one gave up
     * on may run on, and a start would find that VM again: on the disk a discard had taken away, losing all that's done in it,
     * or as one that a job booted and may power off.
     */
    private fun outOfReach(): String? = "The VM may still be running, out of the app's reach. Start it to reach it again, or try again in a minute."
        .takeIf { !active.local.state.value.up() && engines.diskElsewhere() }

    /** [outOfReach] for a VM that was just stopped: one that did stop may hold the disk a moment more. */
    private fun lostOnTheWay(): String? = if (active.local.state.value is VmState.Failed) outOfReach() else null

    /** Why the disk mustn't be copied or replaced now, or null. */
    private fun checkpointBlocked(): String? = localSession.parts.checkpointBlocker()
        ?: jobs.hold.value?.let { "The VM is running the $it; try again when that's done." }
        ?: outOfReach()

    private val world = jobWorld { guestStore.local.name }

    /** What starts the local VM for the jobs its guest declares. */
    val jobs: JobRunner = JobRunner(
        active,
        world,
        object : JobHost {
            override val visible: StateFlow<Boolean> get() = AppForeground.process.visible
            override val tabChanges: Flow<*> get() = localSession.parts.useChanges
            override val tabRuns: Boolean get() = localSession.parts.inUse()

            override fun openTab() = localSession.parts.ensureTab()

            override fun blocked(): String? = active.switchBlocked()
                ?: checkpoints.state.value.work?.let(::workText)
                ?: outOfReach()
                ?: "a disk image is on its way to the phone".takeIf { DiskImage.arriving(app) }
                ?: readiness.checkLocal().unmet.takeIf { it.isNotEmpty() }?.joinToString { it.fix }

            override suspend fun keep(): Boolean = keeper.keepForJob(world.waits.serviceMs)
        },
        appInfo.helloName,
        scope
    )

    /** The focused guest runs but its agent hasn't answered in its engine's [VmEngine.agentLateMs]. */
    val agentLate: StateFlow<Boolean> = _currentSession.flatMapLatest { it.agentLate }.stateIn(scope, SharingStarted.Eagerly, _currentSession.value.agentLate.value)

    /** What every status surface shows for the focused guest. */
    override val status: StateFlow<GuestStatus> = _currentSession.flatMapLatest { it.status }.stateIn(scope, SharingStarted.Eagerly, _currentSession.value.status.value)

    /** [status] of every guest that has a session, by id. */
    internal val statuses: StateFlow<Map<String, GuestStatus>> = _sessions
        .flatMapLatest { all -> combine(all.map { (id, s) -> s.status.map { id to it } }) { it.toMap() } }
        .stateIn(scope, SharingStarted.Eagerly, sessionMap.mapValues { (_, s) -> s.status.value })

    /** The machines watched while they have no session. */
    val watches = Watches(
        guestStore,
        sharedNotify,
        appInfo.helloName,
        scope,
        active.upGuests,
        watchRestMs,
        engines::watchDialer
    )

    private val keeper = ServiceKeeper(scope, active, statuses, controlFlow, settings, checkpoints, watches, jobs, engines, startKeeper)

    /** What the foreground notification says, which [VmService] follows. Off is never true while a keeper is needed. */
    val notice: StateFlow<VmNotice> get() = keeper.notice

    /** Who the phone stays awake for, or null. */
    val wakeHolders: StateFlow<List<WakeHolder>?> get() = keeper.wakeHolders

    /** [wakeHolders] that this process keeps the phone awake for. */
    val wakeHoldersHere: StateFlow<List<WakeHolder>?> get() = keeper.wakeHoldersHere

    private fun onSessionAgentUp(guest: GuestRecord, up: ControlChannel.Link.Up) {
        if (guest is GuestRecord.Local && localSession.capabilities.value.localDisk) {
            scope.launch(Dispatchers.IO) {
                runCatching { DiskImage.setBalloon(app, up.storageBalloon) }.onFailure { Log.w(TAG, "disk balloon mark: ${it.message}") }
            }
        }
    }

    private fun onLocalConfig(cfg: GuestConfig) {
        active.forLocal.guestGpu = cfg.gpu
        active.forLocal.guestGui = localSession.parts.hasGui(cfg)
        jobs.declared(cfg.jobs)
    }

    private fun onGuestRemoved(g: GuestRecord.Remote) {
        val removed = sessionMap.remove(g.id)
        if (removed != null) {
            _sessions.value = sessionMap.toMap()
            removed.features.guestRemoved(g)
            removed.close()
        }
        localSession.features.guestRemoved(g)
        // Its own features may not have heard of the stop, and have none of what an earlier process asked.
        sharedNotify.forget(g.id)
    }

    private fun syncCurrentSession(g: GuestRecord) {
        val prev = _currentSession.value
        val next = ensureSession(g)
        if (prev !== next) {
            if (screenShown) prev.parts.tabs.screenStopped()
            prev.parts.clipboard.forgetSeen()
            _currentSession.value = next
            next.parts.gui.session.shortcuts.update()
            if (screenShown) next.parts.tabs.screenStarted()
        }
    }

    init {
        retryOnNewNetwork()
        // Before any remote exists: its public key is what a machine's owner authorizes first.
        scope.launch(Dispatchers.IO) {
            runCatching { sshKeys.identity() }.onFailure { Log.w(TAG, "no SSH key: $it") }
        }
        scope.launch {
            active.guest.collect { g -> syncCurrentSession(g) }
        }
        scope.launch {
            combine(AppForeground.process.visible, active.state, active.localState, active.upGuests) { visible, guest, local, up ->
                visible || guest.up() || local.up() || up.isNotEmpty()
            }.first { it }
            watches.resume()
        }
        scope.launch { settings.flow(KnobRegistry.forceNoAvf).collect { active.followLocalEngine() } }
        scope.launch { active.forLocal.flow(KnobRegistry.wakeLocks).drop(1).collect { jobs.repair() } }
    }

    /** Registers [MainActivity]'s screen visibility so the focused session's terminals draw. */
    fun screenStarted() {
        screenShown = true
        _currentSession.value.parts.tabs.screenStarted()
    }

    /** Reports that [MainActivity] stopped so terminals pause redrawing. */
    fun screenStopped() {
        screenShown = false
        for (s in sessionMap.values) s.parts.tabs.screenStopped()
    }

    /** Registers the main activity's [Shell], ending any previous one. */
    fun <S : Shell> newShell(make: () -> S): S {
        guard("the older shell's end") { activeShell?.dispose() }
        activeShell = null
        return make().also { activeShell = it }
    }

    /** Ends [s] along with its activity, though the next one may already be active. */
    fun endShell(s: Shell) {
        if (activeShell === s) activeShell = null
        s.dispose()
    }

    /** Offers the main screen's shell a key from a popped-out or monitor window. */
    fun shellKey(e: KeyEvent, window: WindowKey, release: (KeyEvent) -> Unit): Boolean = guard("the shell's key", false) { activeShell?.key(e, window, release) == true }

    /** Looks up a feature on the focused guest (or the shared [NotifyFeature]). */
    @Suppress("UNCHECKED_CAST")
    fun <T : Feature> feature(type: KClass<T>): T? = if (type == NotifyFeature::class) sharedNotify as T else _currentSession.value.features.feature(type)

    /** Looks up a feature on guest [guestId] (or the shared [NotifyFeature]). */
    @Suppress("UNCHECKED_CAST")
    fun <T : Feature> featureOf(guestId: String, type: KClass<T>): T? = if (type == NotifyFeature::class) sharedNotify as T else sessionMap[guestId]?.features?.feature(type)

    /** Guests with a live/connected session, in store order. */
    fun connectedGuests(): List<GuestRecord> {
        val up = active.upGuests.value
        return guestStore.guests.value.filter { it.id in up }
    }

    /** The session for guest [id], or null if it hasn't been opened yet. */
    internal fun sessionOf(id: String): GuestSession? = sessionMap[id]

    /** The session for guest [id], opened if need be, which starts nothing; null for no guest. */
    internal fun openSession(id: String): GuestSession? = guestStore.find(id)?.let(::ensureSession)

    /**
     * Boots the active guest without asking what's missing: an engine that can't
     * start fails with its reason. With [bootMenu], systemd-boot shows its menu in
     * the console (see [BootMenu]), the way back from a generation that
     * won't boot.
     */
    fun start(bootMenu: Boolean = false) {
        // Started for a job already, it's the user's from here on.
        if (active.guest.value is GuestRecord.Local) jobs.claim()
        active.start { e -> if (bootMenu) showBootMenu(e) }
    }

    /** Has the VM that's about to boot on [e] stop at its boot menu, and goes to the console, where that is. */
    private fun showBootMenu(e: VmEngine) {
        if (!e.capabilities.bootMenu) return
        localSession.parts.showConsole()
        BootMenu(console, scope).tap()
    }

    /** Boots or connects guest [id], whether focused or not. */
    fun startGuest(id: String) {
        val rec = guestStore.find(id) ?: return
        ensureSession(rec)
        if (rec is GuestRecord.Local) jobs.claim()
        active.start(id)
    }

    /** Stops guest [id] (gracefully for local, disconnects for remote), whether focused or not. */
    fun stopGuest(id: String) {
        if (id == active.guest.value.id && id == GuestRecord.LOCAL_ID) {
            stop()
            return
        }
        val session = sessionMap[id]
        session?.parts?.terminal?.reopenNoTab()
        active.stop(id) { e ->
            if (!e.capabilities.power || session == null) return@stop false
            session.control.link.value is ControlChannel.Link.Up && session.control.request(Wire.TYPE_POWEROFF)
        }
    }

    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    // Nothing else tells a remote's dialing that the network came back: a VM on this phone needs none.
    private fun retryOnNewNetwork() {
        runCatching {
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = retryNow()
            }
            app.getSystemService(ConnectivityManager::class.java)?.let { cm ->
                cm.registerDefaultNetworkCallback(cb)
                networkCallback = cb
            }
        }.onFailure { Log.w(TAG, "no network callback: $it") }
    }

    /** What was in the way of a remote's dials may have gone: they needn't wait out their backoff. Any thread. */
    fun retryNow() {
        for (s in _sessions.value.values) s.control.retryNow()
        watches.retryNow()
    }

    override fun activate(id: String): Boolean = activate(id, connect = true)

    /** See [ActiveGuest.activate]. */
    fun activate(id: String, connect: Boolean): Boolean {
        val rec = guestStore.find(id) ?: return false
        ensureSession(rec)
        return active.activate(id, connect)
    }

    override fun switchBlocked(): String? = active.switchBlocked()

    /** Debug builds, over adb: `ControlActivity`'s `tcp` extra (see [ActiveGuest.tcpExtra]). */
    fun tcpExtra(raw: Any?) = active.tcpExtra(raw)

    /** A guest runs without its foreground service, so Android may kill a VM with the app at any time. */
    val serviceRefused: StateFlow<Boolean> get() = keeper.serviceRefused

    /** (Re)starts the foreground services that keep what needs them, if anything does; Android refuses them from the background. */
    fun startService() = keeper.startService()

    /** See [ServiceKeeper.retryService]. */
    fun retryService(notifies: Boolean) = keeper.retryService(notifies)

    /** [VmService] reports that it runs in the foreground. */
    fun serviceStarted() = keeper.serviceStarted()

    /** Stops the phone's VM at once, whichever host is in front, as its agent may be what's broken, and boots it into the boot menu. */
    fun restartWithBootMenu() = active.restartLocal { e ->
        jobs.claim()
        showBootMenu(e)
    }

    /** Whether the guests can start: what every way of starting one but a scripted [start] goes by. */
    val readiness = Readiness(app, active, runnable, scope, combine(localSession.parts.setup, settings.flow(KnobRegistry.forceNoAvf)) { _, _ -> })

    /** The guests to choose from: a VM this phone can't run is only one of them while it's in front. */
    val hosts: StateFlow<List<GuestRecord>> = combine(active.guests, active.guest, readiness.local, ::choices)
        .stateIn(scope, SharingStarted.Eagerly, choices(active.guests.value, active.guest.value, readiness.local.value))

    override val hostNames: StateFlow<Map<String, String>> = combine(active.guests, readiness.local, ::names)
        .stateIn(scope, SharingStarted.Eagerly, names(active.guests.value, readiness.local.value))

    /** The VM, or where this phone can't run one another machine, as long as there is one: a connected one first. */
    private fun insteadOf(removed: String): String {
        if (readiness.local.value !is Verdict.CantRunHere) return GuestRecord.LOCAL_ID
        val machines = active.guests.value.mapNotNull { g -> g.id.takeIf { g is GuestRecord.Remote && it != removed } }
        return machines.firstOrNull { sessionMap[it]?.control?.link?.value is ControlChannel.Link.Up } ?: machines.firstOrNull() ?: GuestRecord.LOCAL_ID
    }

    /** [hosts] holds nothing but a VM that this phone can't run. */
    val noHost: StateFlow<Boolean> = combine(active.guests, readiness.local, ::none)
        .stateIn(scope, SharingStarted.Eagerly, none(active.guests.value, readiness.local.value))

    override fun startIfReady(): List<Requirement> = readiness.check().unmet.also { if (it.isEmpty()) start() }

    /** [startIfReady] for guest [id], whether focused or not. */
    fun startIfReady(id: String): List<Requirement> = if (id == active.guest.value.id) {
        startIfReady()
    } else if (id == GuestRecord.LOCAL_ID) {
        readiness.checkLocal().unmet.also { if (it.isEmpty()) startGuest(id) }
    } else {
        startGuest(id)
        emptyList()
    }

    /**
     * The phone just booted: the local VM starts if the user asked for that and
     * it can, and nothing else does, whichever guest is active.
     *
     * @return whether it started
     */
    fun startOnPhoneBoot(): Boolean {
        if (!settings.startOnBoot) return false
        // A job may have been quicker, whose VM would go off again.
        jobs.claim()
        return readiness.checkLocal().unmet.isEmpty() && active.startLocal()
    }

    /** What the app itself does to the local guest's disk now, with its VM off, or null. */
    fun diskWorkUnderWay(): String? = when {
        active.diskHeld.value -> "a checkpoint is being made or restored"
        localSession.parts.setup.value is ManagedFeature.Setup.Working -> "a setup is under way in the app"
        else -> null
    }

    /** The first screen's setup form, a disk's prompt. */
    internal val setupForm get() = localSession.parts.setupForm

    /** The line that lets this app log in to a machine ([dev.nickolaj.pocketnix.engine.remote.SshIdentity.authorizedLine]); null when no key can be made. */
    suspend fun sshAuthorizedLine(): String? = withContext(Dispatchers.IO) { runCatching { sshKeys.identity().authorizedLine }.getOrNull() }

    /** See [GuestSession.reboot], of guest [id], whether focused or not. */
    fun reboot(id: String) {
        sessionMap[id]?.reboot()
    }

    /** Stops the active guest: see [ActiveGuest.stop]. */
    fun stop() {
        val current = active.guest.value
        if (current is GuestRecord.Remote) {
            stopGuest(current.id)
        } else {
            localSession.parts.terminal.reopenNoTab()
            active.stop()
        }
    }

    /** What to ask before a [stop] that a person pressed; null to stop at once, with no window open and no terminal running. */
    fun stopQuestion(): Question? = stopQuestion(active.guest.value.id)

    /** What to ask before stopping guest [id]; null to stop at once. */
    fun stopQuestion(id: String): Question? {
        val s = sessionMap[id] ?: return null
        return s.parts.stopQuestion(s.capabilities.value.power, s.record.value.name)
    }

    /** The VM's own part of the main screen. */
    val appUi = AppUi(this, app, scope, ::checkpointBlocked)

    /** What the VM's [ManagedFeature] asks or failed at, for a main screen with another host in front. */
    private val fromTheVm = object : NoFeatureUi() {
        override val banners: StateFlow<List<Banner>> = combine(localSession.parts.managed.ui!!.banners, localSession.record) { banners, local ->
            bannersElsewhere(local.name, banners) { appUi.switchTo(local.id, connect = false) }
        }.stateIn(scope, SharingStarted.Eagerly, emptyList())
    }

    private fun uisWith(front: GuestSession) = if (front === localSession) front.featureUis else front.featureUis + fromTheVm

    /** The main screen's state: the VM's and the focused session's feature contributions. */
    val ui = MainUi.dynamic(
        scope,
        appUi,
        _currentSession.map(::uisWith).stateIn(scope, SharingStarted.Eagerly, uisWith(_currentSession.value)),
        mainUiOrder
    )

    /** The focused guest's strip. */
    val strip: StripStore get() = _currentSession.value.strip

    /** Reactive flow of the focused guest's [StripStore], for [dev.nickolaj.pocketnix.ui.shell.ShellRoot]. */
    val activeStrip: StateFlow<StripStore> = _currentSession.map { it.strip }.stateIn(scope, SharingStarted.Eagerly, _currentSession.value.strip)

    /** Live workspace summaries for each of [hosts], in store order, for the shell's vertical overview & host switcher. */
    val workspaces: StateFlow<List<WorkspaceSummary>> = combine(hosts, active.guest, _sessions, ::Triple).flatMapLatest { (all, focused, map) ->
        val perGuest = all.map { rec ->
            val s = map[rec.id]
            if (s != null) {
                combine(s.record, s.status, s.state, s.strip.strip, s.strip.entries) { _, _, _, _, _ ->
                    s.summary(focused.id)
                }
            } else {
                flowOf(disconnectedSummary(rec, focused.id))
            }
        }
        if (perGuest.isEmpty()) flowOf(emptyList()) else combine(perGuest) { it.toList() }
    }.stateIn(scope, SharingStarted.Eagerly, hosts.value.map { disconnectedSummary(it, guestStore.active.value.id) })

    private val diagnostics = DebugDiagnostics(app, settings, console, { control }, { _currentSession.value.parts }, watches) { strip }

    /** Opens the focused guest's apps for the shell's launcher page and its overview. */
    internal val appOpener: AppOpener get() = _currentSession.value.appOpener

    /** Debug builds, over adb: where scripted operations run, outliving the activity that started them. */
    val debugScope: CoroutineScope get() = scope

    /** Debug builds, over adb, on the main thread: the control dump, whose first line is the VM's; see [DebugDiagnostics.debugDump]. */
    fun debugDump(only: Int?, lines: Int): List<String> = diagnostics.debugDump(state.value, status.value.phase, active, checkpoints.line(), jobs.line(), sshKeyLine(sshKeys), features.dump(), only, lines)

    /** Debug builds, over adb: see [DebugDiagnostics.debugStats]. */
    fun debugStats(): String = diagnostics.debugStats(active.engine.value.launched)

    /** Stops every session's control link, unregisters system callbacks, closes closeable features and cancels [scope]. */
    override fun close() {
        networkCallback?.let { cb ->
            networkCallback = null
            runCatching { app.getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) }
        }
        for (s in sessionMap.values.toList()) s.close()
        sessionMap.clear()
        scope.cancel()
    }

    init {
        scope.launch(Dispatchers.IO) { hostNames.collect { AppShortcuts.nameHosts(app, it) } }
        scope.launch { readiness.local.collect { v -> localUnset.value = v.unset } }
        // Told only on the local guest, to whom it happened: it waits for a process that starts there.
        if (active.guest.value is GuestRecord.Local) diagnostics.tellLimiterKill(scope)
        scope.launch { engines.deaths.filter { it > 0 }.collect { diagnostics.tellLimiterKill(scope, justNow = true) } }
        // Last, as it may go straight to work.
        jobs.resume()
    }

    private companion object {
        const val TAG = "Vm"

        /** [DiskLock]'s holder for a copy of the disk, beside the engines' ids. */
        const val CHECKPOINT_HOLDER = "checkpoint"

        fun choices(all: List<GuestRecord>, focused: GuestRecord, local: Verdict): List<GuestRecord> = if (local is Verdict.CantRunHere && focused !is GuestRecord.Local) all.filter { it !is GuestRecord.Local } else all

        fun none(all: List<GuestRecord>, local: Verdict): Boolean = local is Verdict.CantRunHere && all.none { it is GuestRecord.Remote }

        fun names(all: List<GuestRecord>, local: Verdict): Map<String, String> = all.filter { it !is GuestRecord.Local || local !is Verdict.CantRunHere }
            .takeIf { it.size > 1 }.orEmpty().associate { it.id to it.name }

        fun disconnectedSummary(rec: GuestRecord, focusedId: String): WorkspaceSummary {
            val local = rec is GuestRecord.Local
            return WorkspaceSummary(rec.id, rec.name, local, GuestStatus(VmPhase.Stopped, boots = local), connected = false, focused = rec.id == focusedId)
        }
    }
}
