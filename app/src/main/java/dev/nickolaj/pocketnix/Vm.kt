package dev.nickolaj.pocketnix

import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.util.Log
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.WakeHolder
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.AppForeground
import dev.nickolaj.pocketnix.core.AppInfo
import dev.nickolaj.pocketnix.core.Features
import dev.nickolaj.pocketnix.core.GuestLifecycle
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.GuestStore
import dev.nickolaj.pocketnix.core.Knob
import dev.nickolaj.pocketnix.core.Requirement
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.core.dirIn
import dev.nickolaj.pocketnix.core.peerText
import dev.nickolaj.pocketnix.core.vmPhase
import dev.nickolaj.pocketnix.engine.ConsoleLog
import dev.nickolaj.pocketnix.engine.VmEngine
import dev.nickolaj.pocketnix.engine.disk.AndroidDiskFs
import dev.nickolaj.pocketnix.engine.disk.BootMenu
import dev.nickolaj.pocketnix.engine.disk.Checkpoint
import dev.nickolaj.pocketnix.engine.disk.DiskFs
import dev.nickolaj.pocketnix.engine.disk.DiskImage
import dev.nickolaj.pocketnix.engine.disk.DiskLock
import dev.nickolaj.pocketnix.engine.remote.sshKeyLine
import dev.nickolaj.pocketnix.gui.GuiFeature
import dev.nickolaj.pocketnix.host.HostMonitor
import dev.nickolaj.pocketnix.managed.ManagedFeature
import dev.nickolaj.pocketnix.notify.NotifyFeature
import dev.nickolaj.pocketnix.service.GuestJobService
import dev.nickolaj.pocketnix.service.VmHostService
import dev.nickolaj.pocketnix.service.VmNotice
import dev.nickolaj.pocketnix.service.VmService
import dev.nickolaj.pocketnix.service.hostNotice
import dev.nickolaj.pocketnix.service.vmNotice
import dev.nickolaj.pocketnix.service.wakeHoldersOf
import dev.nickolaj.pocketnix.service.wakeText
import dev.nickolaj.pocketnix.service.withJob
import dev.nickolaj.pocketnix.ui.MainUi
import dev.nickolaj.pocketnix.ui.shell.AppOpener
import dev.nickolaj.pocketnix.ui.shell.StripEvent
import dev.nickolaj.pocketnix.ui.shell.StripStore
import java.io.Closeable
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The app's guests ([active]), the agent's control link, and the features
 * ([features]) that run on the active one. Owned by [PocketnixApp]; a
 * foreground service keeps the process alive while a guest that lives in it is
 * up or a machine is watched ([VmService]), and another a local VM in its own process ([VmHostService]).
 */
class Vm internal constructor(
    private val app: Context,
    /** Where everything of the VM's runs: the main thread in the app. */
    main: CoroutineDispatcher = Dispatchers.Main.immediate,
    /** The same thread, but never at once: see [StripStore]. */
    posted: CoroutineDispatcher = Dispatchers.Main,
    private val engines: AppEngines = AppEngines(app, BuildConfig.DEBUG),
    diskFs: DiskFs = AndroidDiskFs(app.filesDir),
    /** Starts a foreground service; throws where Android refuses it. */
    private val startKeeper: (Class<out Service>) -> Unit = { app.startForegroundService(Intent(app, it)) },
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
    val control = ControlChannel(scope, appInfo.helloName)

    private val parts: AppFeatures = AppFeatures(app, scope, appInfo, settings, guestStore, console, control, prefs, { this }) { active.engine.value.dialer }

    private val engineKnob = engineKnob(guestStore)

    /** Every knob this build has: [KnobRegistry.all] over its features. */
    val knobs: List<Knob<*>> = KnobRegistry.all(parts.list, listOf(engineKnob))

    /** The settings dialog's rows, in order. */
    val settingsRows: List<KnobRow<*>> = KnobRegistry.rows +
        KnobRow(parts.clipboardOptIn, "Send this phone's clipboard to the machine", toggle = true to false, remoteOnly = true) +
        KnobRow(engineKnob, "Engine of the VM", localOnly = true, developer = true, choiceLabels = ENGINE_LABELS)

    /** The active guest, what runs it, and starting, stopping, switching and removing guests. */
    val active: ActiveGuest = ActiveGuest(
        guestStore,
        { id -> engines.local(id, runnable()) { running -> running.adopt(settings.of(guestStore.local)::vm, console) } },
        engines::remote,
        settings,
        console,
        control,
        scope,
        appInfo.debug,
        { features },
        parts.guestData(),
        ::startService,
        parts::switchBlocker,
        parts::warnMemoryLimit,
        { AppForeground.process.visible.value },
        DiskLock.claim(app, CHECKPOINT_HOLDER),
        mayBoot = { checkpoints.settle() },
        leavingLocal = { jobs.leavingLocal() }
    )

    /** The copy of the local guest's disk to go back to. Here, as it finishes a discard cut short before anything can start the VM. */
    val checkpoints: Checkpoints = Checkpoints(active, Checkpoint(app.filesDir, diskFs), parts.localManaged, scope, ::checkpointBlocked, ::lostOnTheWay) { readiness.check() }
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
    private fun checkpointBlocked(): String? = parts.checkpointBlocker()
        ?: jobs.hold.value?.let { "The guest is running the $it; try again when that's done." }
        ?: outOfReach()

    private val world = jobWorld { guestStore.local.name }

    /** What starts the local VM for the jobs its guest declares. */
    val jobs: JobRunner = JobRunner(
        active,
        world,
        object : JobHost {
            override val visible: StateFlow<Boolean> get() = AppForeground.process.visible
            override val tabChanges: Flow<*> get() = parts.useChanges
            override val tabRuns: Boolean get() = parts.inUse()

            override fun openTab() = parts.ensureTab()

            override fun blocked(): String? = active.switchBlocked()
                ?: checkpoints.state.value.work?.let(::workText)
                ?: outOfReach()
                ?: "a disk image is on its way to the phone".takeIf { DiskImage.arriving(app) }
                ?: readiness.local().unmet.takeIf { it.isNotEmpty() }?.joinToString { it.fix }

            override suspend fun keep(): Boolean = keepForJob(world.waits.serviceMs)
        },
        appInfo.helloName,
        scope
    )

    private val _agentLate = MutableStateFlow(false)

    /** The guest runs but its agent hasn't answered in its engine's [VmEngine.agentLateMs]: maybe a generation that won't boot. */
    val agentLate: StateFlow<Boolean> = _agentLate.asStateFlow()

    private fun statusOf(phase: VmPhase, guest: GuestRecord) = GuestStatus(phase, boots = guest is GuestRecord.Local)

    /** What every status surface shows (see [vmPhase]). */
    override val status: StateFlow<GuestStatus> =
        combine(
            combine(state, control.link, stopping, agentLate, control.config) { s, link, stop, late, cfg -> vmPhase(s, link, stop, late, cfg?.hostname) },
            active.guest,
            ::statusOf
        ).stateIn(scope, SharingStarted.Eagerly, statusOf(vmPhase(state.value, control.link.value, stopping.value, agentLate.value, control.config.value?.hostname), active.guest.value))

    /** The machines watched beside the active guest. */
    val watches = Watches(guestStore, parts.list.filterIsInstance<NotifyFeature>().single(), appInfo.helloName, scope, engines::watchDialer)

    /** Android refused the service of the local VM's own process, so only this one keeps that. */
    private val hostRefused = MutableStateFlow(false)

    /** The local VM has no need of this process, or of its service. */
    private val localKeepsItself: StateFlow<Boolean> =
        combine(active.localOwnProcess, hostRefused) { own, refused -> own && !refused }.stateIn(scope, SharingStarted.Eagerly, active.localOwnProcess.value)

    /** What the foreground notification says, which [VmService] follows. Off is never true while [mainKeeps] is. */
    val notice: StateFlow<VmNotice> =
        combine(active.guest, status, active.localState, active.guests, localKeepsItself, active.diskHeld, checkpoints.state, watches.running, jobs.hold) { noticeNow() }
            .stateIn(scope, SharingStarted.Eagerly, noticeNow())

    private fun noticeNow(): VmNotice {
        val notice = vmNotice(
            active.guest.value,
            status.value,
            active.localState.value,
            active.guests.value.first().name,
            localKeepsItself.value,
            work = diskWork(),
            watching = watches.running.value.map { it.name },
            job = jobs.hold.value
        )
        // [status] follows the engine a moment late: a VM just started again must keep the service that kept its disk's work.
        return if (notice.off && mainKeeps()) notice.copy(off = false) else notice
    }

    /** What the notice says the app does on the local VM's disk, while it holds that. */
    private fun diskWork(): String? = if (active.diskHeld.value) checkpoints.state.value.work?.let(::workText) ?: "Working on the VM's disk…" else null

    private val guestHolders: StateFlow<List<WakeHolder>?> =
        combine(control.wake, control.link, state, settings.flow(KnobRegistry.wakeLocks)) { wake, link, s, allowed ->
            wakeHoldersOf(wake, link is ControlChannel.Link.Up, s == VmState.Running, allowed)
        }.stateIn(scope, SharingStarted.Eagerly, null)

    /** [JobRunner.hold] as a reason to stay awake, which the local guest's own setting decides; the active guest's tells of a change of it. */
    private val jobHolder: Flow<String?> = combine(jobs.hold, settings.flow(KnobRegistry.wakeLocks)) { job, _ -> job.takeIf { active.forLocal[KnobRegistry.wakeLocks] } }

    /** Who the phone stays awake for (see [wakeHoldersOf] and [withJob]), or null. */
    val wakeHolders: StateFlow<List<WakeHolder>?> =
        combine(guestHolders, jobHolder, ::withJob).stateIn(scope, SharingStarted.Eagerly, null)

    /** [wakeHolders] that this process keeps the phone awake for: not those of a local VM that keeps itself, but for a job, whose VM may yet have to boot. */
    val wakeHoldersHere: StateFlow<List<WakeHolder>?> =
        combine(guestHolders, active.guest, localKeepsItself, jobHolder) { holders, guest, itself, job -> withJob(holders.takeUnless { itself && guest is GuestRecord.Local }, job) }
            .stateIn(scope, SharingStarted.Eagerly, null)

    /** The features, attached while the agent is connected. */
    val features: Features = Features(
        scope,
        parts.list,
        control,
        { active.engine.value.dialer },
        state.map { it == VmState.Running }.stateIn(scope, SharingStarted.Eagerly, state.value == VmState.Running),
        active.capabilities,
        active.guest,
        appInfo,
        settings,
        AppForeground.process.visible
    ) { ev ->
        // [jobs] hears it on its own stream.
        if (ev.optString("type") != Wire.TYPE_JOB_STATE) Log.i(TAG, "ignoring agent push ${peerText(ev.optString("type"))}")
    }

    init {
        retryOnNewNetwork()
        // Before any remote exists: its public key is what a machine's owner authorizes first.
        scope.launch(Dispatchers.IO) {
            runCatching { sshKeys.identity() }.onFailure { Log.w(TAG, "no SSH key: $it") }
        }
        // Told only on the local guest, to whom it happened: it waits for a process that starts there.
        if (active.guest.value is GuestRecord.Local) parts.tellLimiterKill(scope)
        scope.launch { engines.deaths.filter { it > 0 }.collect { parts.tellLimiterKill(scope, justNow = true) } }
        scope.launch {
            combine(active.localOwnProcess, active.guests, active.guest, status, wakeHolders) { own, guests, guest, status, holders ->
                val local = guest is GuestRecord.Local
                if (own) hostNotice(guests.first(), status, local, holders?.takeIf { local }?.let(::wakeText)) else null
            }.filterNotNull().distinctUntilChanged().collect(engines::tellHosts)
        }
        scope.launch {
            control.link.filterIsInstance<ControlChannel.Link.Up>().collect { up ->
                if (active.capabilities.value.localDisk) {
                    withContext(Dispatchers.IO) {
                        runCatching { DiskImage.setBalloon(app, up.storageBalloon) }.onFailure { Log.w(TAG, "disk balloon mark: ${it.message}") }
                    }
                }
            }
        }
        scope.launch {
            // Down, not Refused: an agent that answers (a version mismatch) booted fine.
            combine(state, control.link, active.engine) { s, link, e -> e.agentLateMs.takeIf { s == VmState.Running && link is ControlChannel.Link.Down } }
                .distinctUntilChanged()
                .collectLatest { lateMs ->
                    _agentLate.value = false
                    if (lateMs != null) {
                        delay(lateMs)
                        _agentLate.value = true
                    }
                }
        }
        scope.launch {
            combine(AppForeground.process.visible, active.state, active.localState) { visible, guest, local -> visible || guest.up() || local.up() }.first { it }
            watches.resume()
        }
        scope.launch {
            watches.running.map { it.isNotEmpty() }.distinctUntilChanged().collectLatest { any ->
                if (!any) return@collectLatest
                // The service ends at a notice that's off, so not before this one's word of the watch.
                notice.first { !it.off }
                startService()
            }
        }
        scope.launch { settings.flow(KnobRegistry.forceNoAvf).collect { active.followLocalEngine() } }
        scope.launch {
            // Kept for the next start: the GPU is fixed while the VM runs.
            control.config.map { it?.gpu }.distinctUntilChanged().collect { if (it != null) settings.guestGpu = it }
        }
        scope.launch {
            // Kept for the next start: so is the RAM.
            control.config.map { c -> c?.let(parts::hasGui) }.distinctUntilChanged().collect { if (it != null) settings.guestGui = it }
        }
        scope.launch {
            // The phone starts no machine but its own, so another's jobs are none.
            control.config.map { c -> c?.jobs?.takeIf { active.guest.value is GuestRecord.Local } }.distinctUntilChanged().collect { if (it != null) jobs.declared(it) }
        }
        scope.launch { settings.flow(KnobRegistry.wakeLocks).drop(1).collect { jobs.repair() } }
    }

    /**
     * Boots the active guest without asking what's missing: an engine that can't
     * start fails with its reason. With [bootMenu], systemd-boot shows its menu in
     * the console (see [BootMenu]), the way back from a generation that
     * won't boot.
     */
    fun start(bootMenu: Boolean = false) {
        // Started for a job already, it's the user's from here on.
        if (active.guest.value is GuestRecord.Local) jobs.claim()
        active.start { e ->
            if (bootMenu && e.capabilities.bootMenu) {
                parts.showConsole()
                BootMenu(console, scope).tap()
            }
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
        control.retryNow()
        watches.retryNow()
    }

    override fun activate(id: String): Boolean = active.activate(id)

    override fun switchBlocked(): String? = active.switchBlocked()

    /** Debug builds, over adb: `ControlActivity`'s `tcp` extra (see [ActiveGuest.tcpExtra]). */
    fun tcpExtra(raw: Any?) = active.tcpExtra(raw)

    private val _serviceRefused = MutableStateFlow(false)

    /** A guest runs without its foreground service, so Android may kill a VM with the app at any time. */
    val serviceRefused: StateFlow<Boolean> = _serviceRefused.asStateFlow()

    /**
     * Something needs this process and so [VmService]: a remote's connection, a watched machine's, a local VM that lives in it
     * or that has only this process to keep its own, work on the disk of one that's off, or a job, which sees to the VM's end.
     */
    private fun mainKeeps(): Boolean {
        val local = active.local
        val remoteUp = active.engine.value.let { it !== local && it.state.value.up() }
        return remoteUp || (local.state.value.up() && (!local.ownProcess || hostRefused.value)) || active.diskHeld.value || watches.running.value.isNotEmpty() || jobs.hold.value != null
    }

    /** [VmService] has said that it runs since the last [startService]. */
    private val serviceRuns = MutableStateFlow(false)

    /** [JobHost.keep]: a service that [waitMs] hears nothing of counts as refused. */
    private suspend fun keepForJob(waitMs: Long): Boolean = withTimeoutOrNull(waitMs) {
        // The service ends at a notice that's off.
        notice.first { !it.off }
        if (!startServices()) return@withTimeoutOrNull false
        serviceRuns.first { it }
    } ?: false

    /** (Re)starts the foreground services that keep what needs them, if anything does; Android refuses them from the background. */
    fun startService() {
        startServices()
    }

    /** [startService]; false when [VmService] was needed and refused. */
    private fun startServices(): Boolean {
        serviceRuns.value = false
        val hosted = active.local.let { it.ownProcess && it.state.value.up() }
        hostRefused.value = hosted && !started(VmHostService::class.java)
        val mainRefused = mainKeeps() && !started(VmService::class.java)
        _serviceRefused.value = hostRefused.value || mainRefused
        return !mainRefused
    }

    private fun started(service: Class<out Service>): Boolean = runCatching { startKeeper(service) }
        .onFailure { Log.w(TAG, "${service.simpleName} refused: ${it.message}") }
        .isSuccess

    /** The app is in front, where Android refuses no service: one it refused starts now. */
    fun retryService() {
        // Whether a VM found running has its service, nothing here can tell; to start it again changes nothing.
        if (serviceRefused.value || active.localOwnProcess.value) startService()
    }

    /** [VmService] reports that it runs in the foreground. */
    fun serviceStarted() {
        serviceRuns.value = true
        _serviceRefused.value = hostRefused.value
    }

    /** Stops the VM at once (its agent may be what's broken) and boots it into the boot menu. */
    fun restartWithBootMenu() = active.forceStop { start(bootMenu = true) }

    /** Whether the guests can start: what every way of starting one but a scripted [start] goes by. */
    val readiness = Readiness(app, active, runnable, scope, combine(parts.setup, settings.flow(KnobRegistry.forceNoAvf)) { _, _ -> })

    override fun startIfReady(): List<Requirement> = readiness.check().unmet.also { if (it.isEmpty()) start() }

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
        return readiness.local().unmet.isEmpty() && active.startLocal()
    }

    /** What the app itself does to the local guest's disk now, with its VM off, or null. */
    fun diskWorkUnderWay(): String? = when {
        active.diskHeld.value -> "a checkpoint is being made or restored"
        parts.setup.value is ManagedFeature.Setup.Working -> "a setup is under way in the app"
        else -> null
    }

    /** The first screen's setup form, a disk's prompt. */
    internal val setupForm get() = parts.setupForm

    /** The line that lets this app log in to a machine ([dev.nickolaj.pocketnix.engine.remote.SshIdentity.authorizedLine]); null when no key can be made. */
    suspend fun sshAuthorizedLine(): String? = withContext(Dispatchers.IO) { runCatching { sshKeys.identity().authorizedLine }.getOrNull() }

    /** Asks the guest to reboot; the engine boots it again (into the default generation). */
    fun reboot() {
        scope.launch { control.request(Wire.TYPE_REBOOT) }
    }

    /** Stops the active guest: see [ActiveGuest.stop]. */
    fun stop() = active.stop()

    /** What to ask before a [stop] that a person pressed; null to stop at once, with no window open and no terminal running. */
    fun stopQuestion(): String? = parts.stopQuestion(active.capabilities.value.power, active.guest.value.name)

    /** The VM's own part of the main screen. */
    val appUi = AppUi(this, app, scope, parts::windowTitles, ::checkpointBlocked, parts::showConsole)

    /** The main screen's state: the VM's and the features' contributions. */
    val ui = MainUi(scope, listOf(appUi) + parts.list.mapNotNull { it.ui }, mainUiOrder)

    /** The shell's windows, in its order. */
    val strip = StripStore(scope, posted, ui.windows, ui.focusRequests, active.guest, { id -> guestStore.find(id)?.dirIn(app.filesDir) }, onFocused = { key ->
        val tabId = when (key?.kind) {
            dev.nickolaj.pocketnix.core.WindowKind.CONSOLE -> parts.tabs.console.id
            dev.nickolaj.pocketnix.core.WindowKind.TERMINAL -> key.id.toIntOrNull()
            else -> null
        }
        parts.tabs.focusChanged(tabId)
    })

    /** Opens the guest's apps for the shell's launcher page and its overview. */
    internal val appOpener = parts.list.filterIsInstance<GuiFeature>().single().backends.let { gui ->
        gui.wayland.launched = { strip.send(StripEvent.Launch(it)) }
        AppOpener(scope, strip.strip, strip::send, active.guest, ::startIfReady, { app, action, newWindow -> gui.wayland.openApp(app, action, newWindow, tell = false) }, gui.wayland.launches, gui::keyOf) {
            gui.active.first { it.launcher == null }::open
        }
    }

    /** Debug builds, over adb: where scripted operations run, outliving the activity that started them. */
    val debugScope: CoroutineScope get() = scope

    /** Debug builds, over adb, on the main thread: the control dump, whose first line is the VM's; see [AppFeatures.debugDump]. */
    fun debugDump(only: Int?, lines: Int): List<String> = parts.debugDump(state.value, status.value.phase, active, checkpoints.line(), jobs.line(), sshKeyLine(sshKeys), features.dump(), only, lines)

    /** Debug builds, over adb: see [AppFeatures.debugStats]. */
    fun debugStats(): String = parts.debugStats(active.engine.value.launched)

    /** Stops the control link, unregisters system callbacks, closes closeable features and cancels [scope]. */
    override fun close() {
        networkCallback?.let { cb ->
            networkCallback = null
            runCatching { app.getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) }
        }
        control.stop()
        for (f in parts.list) runCatching { (f as? Closeable)?.close() }
        scope.cancel()
    }

    init {
        // Last, as it may go straight to work.
        jobs.resume()
    }

    private companion object {
        const val TAG = "Vm"

        /** [DiskLock]'s holder for a copy of the disk, beside the engines' ids. */
        const val CHECKPOINT_HOLDER = "checkpoint"
    }
}
