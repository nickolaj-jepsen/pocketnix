package dev.nickolaj.pocketnix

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
import dev.nickolaj.pocketnix.core.KnobType
import dev.nickolaj.pocketnix.core.Requirement
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.core.peerText
import dev.nickolaj.pocketnix.core.vmPhase
import dev.nickolaj.pocketnix.engine.ConsoleLog
import dev.nickolaj.pocketnix.engine.VmEngine
import dev.nickolaj.pocketnix.engine.disk.BootMenu
import dev.nickolaj.pocketnix.engine.disk.DiskImage
import dev.nickolaj.pocketnix.engine.remote.sshKeyLine
import dev.nickolaj.pocketnix.service.VmNotice
import dev.nickolaj.pocketnix.service.VmService
import dev.nickolaj.pocketnix.service.vmNotice
import dev.nickolaj.pocketnix.service.wakeHoldersOf
import dev.nickolaj.pocketnix.ui.MainUi
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The app's guests ([active]), the agent's control link, and the features
 * ([features]) that run on the active one. Owned by [PocketnixApp]; the
 * foreground service keeps the process (and so a local VM) alive while any
 * guest is up.
 */
class Vm internal constructor(
    private val app: Context,
    /** Where everything of the VM's runs: the main thread in the app. */
    main: CoroutineDispatcher = Dispatchers.Main.immediate,
    engines: AppEngines = AppEngines(app, BuildConfig.DEBUG)
) : GuestLifecycle {
    // A failed coroutine logs instead of crashing the app, and with it the VM.
    private val scope = CoroutineScope(
        SupervisorJob() + main + CoroutineExceptionHandler { _, e -> Log.e(TAG, "coroutine failed", e) }
    )
    private val sshKeys = engines.sshKeys
    private val appInfo = AppInfo(BuildConfig.VERSION_NAME, BuildConfig.DEBUG)
    private val sharedPrefs = SharedKnobPrefs(app.getSharedPreferences(Settings.PREFS, Context.MODE_PRIVATE))
    private val prefs: (String) -> KnobPrefs = { name -> SharedKnobPrefs(app.getSharedPreferences(name, Context.MODE_PRIVATE)) }

    // The preference itself: a knob's value through Settings asks this what's visible.
    private val runnable: () -> Set<String> = { engines.runnable(appInfo.debug && sharedPrefs.read(KnobRegistry.forceNoAvf.id, KnobType.BOOL) == true) }

    // Before anything that reads a guest's name of a preference or a file.
    private val guestStore = GuestStore(app.filesDir, AppEngines.DEFAULT_LOCAL) { legacyTcpSeed(sharedPrefs, appInfo.debug) }
    val settings = Settings(prefs, { guestStore.active.value }, KnobInputs(appInfo, runnable))
    val console = ConsoleLog()
    val control = ControlChannel(scope, appInfo.helloName)

    /** The clipboard's opt-in, per machine: on the feature that reads it and in the settings dialog's rows. */
    private val clipboardOptIn = clipboardOptInKnob(prefs, { active.connection.value.record }) { parts.clipboardConsentWritten() }

    private val parts: AppFeatures = AppFeatures(app, scope, appInfo, settings, guestStore, console, control, clipboardOptIn, { this }) { active.engine.value.dialer }

    private val engineKnob = engineKnob(guestStore)

    /** Every knob this build has: [KnobRegistry.all] over its features. */
    val knobs: List<Knob<*>> = KnobRegistry.all(parts.list, listOf(engineKnob))

    /** The settings dialog's rows, in order. */
    val settingsRows: List<KnobRow<*>> = KnobRegistry.rows +
        KnobRow(clipboardOptIn, "Send this phone's clipboard to the machine", toggle = true to false, remoteOnly = true) +
        KnobRow(engineKnob, "Engine of the VM", localOnly = true, developer = true, choiceLabels = ENGINE_LABELS)

    /** The active guest, what runs it, and starting, stopping, switching and removing guests. */
    val active: ActiveGuest = ActiveGuest(
        guestStore,
        { id -> engines.local(id, runnable()) },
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
        { AppForeground.process.visible.value }
    )
    val engine: StateFlow<VmEngine> get() = active.engine
    override val state: StateFlow<VmState> get() = active.state
    override val guests: StateFlow<List<GuestRecord>> get() = active.guests
    val stopping: StateFlow<Boolean> get() = active.stopping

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

    /** What the foreground notification says, which [VmService] follows. */
    val notice: StateFlow<VmNotice> =
        combine(active.guest, status, active.localState, active.guests) { guest, status, local, guests -> vmNotice(guest, status, local, guests.first().name) }
            .stateIn(scope, SharingStarted.Eagerly, vmNotice(active.guest.value, status.value, active.localState.value, active.guests.value.first().name))

    /** Who the phone stays awake for (see [wakeHoldersOf]), or null. */
    val wakeHolders: StateFlow<List<WakeHolder>?> =
        combine(control.wake, control.link, state, settings.flow(KnobRegistry.wakeLocks)) { wake, link, s, allowed ->
            wakeHoldersOf(wake, link is ControlChannel.Link.Up, s == VmState.Running, allowed)
        }.stateIn(scope, SharingStarted.Eagerly, null)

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
    ) { ev -> Log.i(TAG, "ignoring agent push ${peerText(ev.optString("type"))}") }

    init {
        retryOnNewNetwork()
        // Before any remote exists: its public key is what a machine's owner authorizes first.
        scope.launch(Dispatchers.IO) {
            runCatching { sshKeys.identity() }.onFailure { Log.w(TAG, "no SSH key: $it") }
        }
        // Told only on the local guest, to whom it happened: it waits for a process that starts there.
        if (active.guest.value is GuestRecord.Local) parts.tellLimiterKill(scope)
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
        scope.launch { settings.flow(KnobRegistry.forceNoAvf).collect { active.followLocalEngine() } }
        scope.launch {
            // Kept for the next start: the GPU is fixed while the VM runs.
            control.config.map { it?.gpu }.distinctUntilChanged().collect { if (it != null) settings.guestGpu = it }
        }
    }

    /**
     * Boots the active guest without asking what's missing: an engine that can't
     * start fails with its reason. With [bootMenu], systemd-boot shows its menu in
     * the console tab (see [BootMenu]), the way back from a generation that
     * won't boot.
     */
    fun start(bootMenu: Boolean = false) = active.start { e ->
        if (bootMenu && e.capabilities.bootMenu) {
            parts.showConsole()
            BootMenu(console, scope).tap()
        }
    }

    // Nothing else tells a remote's dialing that the network came back: a VM on this phone needs none.
    private fun retryOnNewNetwork() {
        runCatching {
            app.getSystemService(ConnectivityManager::class.java)?.registerDefaultNetworkCallback(
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) = control.retryNow()
                }
            )
        }.onFailure { Log.w(TAG, "no network callback: $it") }
    }

    override fun activate(id: String): Boolean = active.activate(id)

    override fun switchBlocked(): String? = active.switchBlocked()

    /** Debug builds, over adb: `ControlActivity`'s `tcp` extra (see [ActiveGuest.tcpExtra]). */
    fun tcpExtra(raw: Any?) = active.tcpExtra(raw)

    private val _serviceRefused = MutableStateFlow(false)

    /** The VM runs without its foreground service, so Android may kill it with the app at any time. */
    val serviceRefused: StateFlow<Boolean> = _serviceRefused.asStateFlow()

    /** (Re)starts the foreground service while the VM runs; Android refuses it from the background. */
    fun startService() {
        if (!active.anyUp()) return
        _serviceRefused.value = runCatching { app.startForegroundService(Intent(app, VmService::class.java)) }
            .onFailure { Log.w(TAG, "foreground service refused: ${it.message}") }
            .isFailure
    }

    /** The service reports that it runs in the foreground. */
    fun serviceStarted() {
        _serviceRefused.value = false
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
    fun startOnPhoneBoot(): Boolean = settings.startOnBoot && readiness.local().unmet.isEmpty() && active.startLocal()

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

    /** The VM's own part of the main screen. */
    val appUi = AppUi(this, app, scope, parts::windowTitles, parts::showConsole)

    /** The main screen's state: the VM's and the features' contributions. */
    val ui = MainUi(scope, listOf(appUi) + parts.list.mapNotNull { it.ui }, parts.uiOrder)

    /** Debug builds, over adb: where scripted operations run, outliving the activity that started them. */
    val debugScope: CoroutineScope get() = scope

    /** Debug builds, over adb, on the main thread: the control dump, whose first line is the VM's; see [AppFeatures.debugDump]. */
    fun debugDump(only: Int?, lines: Int): List<String> = parts.debugDump(state.value, status.value.phase, active, sshKeyLine(sshKeys), features.dump(), only, lines)

    /** Debug builds, over adb: see [AppFeatures.debugStats]. */
    fun debugStats(): String = parts.debugStats(active.engine.value.launched)

    private companion object {
        const val TAG = "Vm"
    }
}
