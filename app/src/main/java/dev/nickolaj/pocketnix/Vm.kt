package dev.nickolaj.pocketnix

import android.content.Context
import android.content.Intent
import android.util.Log
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.WakeHolder
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.AppForeground
import dev.nickolaj.pocketnix.core.AppInfo
import dev.nickolaj.pocketnix.core.Features
import dev.nickolaj.pocketnix.core.GuestLifecycle
import dev.nickolaj.pocketnix.core.Requirement
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.core.vmPhase
import dev.nickolaj.pocketnix.engine.BootMenu
import dev.nickolaj.pocketnix.engine.ConsoleLog
import dev.nickolaj.pocketnix.engine.DiskImage
import dev.nickolaj.pocketnix.engine.VmEngine
import dev.nickolaj.pocketnix.service.VmService
import dev.nickolaj.pocketnix.service.wakeHoldersOf
import dev.nickolaj.pocketnix.ui.MainUi
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The app's one VM: its engine and lifecycle, the agent's control link, and
 * the features ([features]) that run on it. Owned by [PocketnixApp]; the
 * foreground service keeps the process (and so this) alive while the VM runs.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Vm(private val app: Context) : GuestLifecycle {
    // A failed coroutine logs instead of crashing the app, and with it the VM.
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, e -> Log.e(TAG, "coroutine failed", e) }
    )
    val settings = Settings(app)
    val console = ConsoleLog()
    private val appInfo = AppInfo(BuildConfig.VERSION_NAME, BuildConfig.DEBUG)
    val control = ControlChannel(scope, appInfo.helloName)

    private val parts = AppFeatures(app, scope, appInfo, settings, console, control, { this }) { _engine.value.dialer }

    val sharedFolders = parts.sharedFolders
    val terminalActions = parts.terminalActions

    private val engines = AppEngines(app, settings)
    private val _engine = MutableStateFlow(engines.picked())
    val engine: StateFlow<VmEngine> = _engine.asStateFlow()
    override val state: StateFlow<VmState> = _engine.flatMapLatest { it.state }.stateIn(scope, SharingStarted.Eagerly, VmState.Stopped)

    private val _stopping = MutableStateFlow(false)
    val stopping: StateFlow<Boolean> = _stopping.asStateFlow()

    private val _agentLate = MutableStateFlow(false)

    /** The guest runs but its agent hasn't answered in [AGENT_LATE_MS]: maybe a generation that won't boot. */
    val agentLate: StateFlow<Boolean> = _agentLate.asStateFlow()

    /** What every status surface shows (see [vmPhase]). */
    override val phase: StateFlow<VmPhase> =
        combine(state, control.link, stopping, agentLate, control.config) { s, link, stop, late, cfg -> vmPhase(s, link, stop, late, cfg?.hostname) }
            .stateIn(scope, SharingStarted.Eagerly, vmPhase(state.value, control.link.value, stopping.value, agentLate.value, control.config.value?.hostname))

    private val wakeLocksAllowed = settings.flow(KnobRegistry.wakeLocks)

    /** Who the phone stays awake for (see [wakeHoldersOf]), or null. */
    val wakeHolders: StateFlow<List<WakeHolder>?> =
        combine(control.wake, control.link, state, wakeLocksAllowed) { wake, link, s, allowed ->
            wakeHoldersOf(wake, link is ControlChannel.Link.Up, s == VmState.Running, allowed)
        }.stateIn(scope, SharingStarted.Eagerly, null)

    /** The features, attached while the agent is connected. */
    val features = Features(
        scope,
        parts.list,
        control,
        { _engine.value.dialer },
        state.map { it == VmState.Running }.stateIn(scope, SharingStarted.Eagerly, state.value == VmState.Running),
        _engine.map { it.capabilities }.stateIn(scope, SharingStarted.Eagerly, _engine.value.capabilities),
        MutableStateFlow(AppEngines.LOCAL_GUEST).asStateFlow(),
        appInfo,
        settings,
        AppForeground.process.visible
    ) { ev -> Log.i(TAG, "ignoring agent push ${ev.optString("type")}") }

    init {
        scope.launch {
            control.link.filterIsInstance<ControlChannel.Link.Up>().collect { up ->
                if (_engine.value.capabilities.localDisk) {
                    withContext(Dispatchers.IO) {
                        runCatching { DiskImage.setBalloon(app, up.storageBalloon) }.onFailure { Log.w(TAG, "disk balloon mark: ${it.message}") }
                    }
                }
            }
        }
        scope.launch {
            // Down, not Refused: an agent that answers (a version mismatch) booted fine.
            combine(state, control.link) { s, link -> s == VmState.Running && link is ControlChannel.Link.Down }
                .distinctUntilChanged()
                .collectLatest { waiting ->
                    _agentLate.value = false
                    if (waiting) {
                        delay(AGENT_LATE_MS)
                        _agentLate.value = true
                    }
                }
        }
        scope.launch { state.collect { s -> control.follow(s, _engine.value.dialer) } }
        scope.launch {
            // Kept for the next start: the GPU is fixed while the VM runs.
            control.config.map { it?.gpu }.distinctUntilChanged().collect { if (it != null) settings.guestGpu = it }
        }
    }

    /** Re-reads the backend setting; only while stopped. */
    fun reloadEngine() {
        if (state.value == VmState.Running || state.value == VmState.Starting) return
        _engine.value = engines.picked()
    }

    /**
     * Boots the VM. With [bootMenu], systemd-boot shows its menu in the
     * console tab (see [BootMenu]), the way back from a generation that
     * won't boot.
     */
    override fun start(bootMenu: Boolean) {
        // The guest still runs while it powers off: start once it's down.
        if (_stopping.value) {
            scope.launch {
                _stopping.first { !it }
                state.first { it != VmState.Running && it != VmState.Starting }
                start(bootMenu)
            }
            return
        }
        reloadEngine()
        if (state.value == VmState.Running || state.value == VmState.Starting) return
        val e = _engine.value
        if (bootMenu && e.capabilities.bootMenu) {
            parts.showConsole()
            BootMenu(console, scope).tap()
        }
        if (e.ownsGuest) {
            MemoryLimit.read(app)?.warning(settings.memoryMb)?.let { console.append("\r\n[pocketnix: $it]\r\n") }
        }
        // The engine claims Starting first, so the service never starts into a Stopped state and quits.
        e.start(settings::vm, console)
        startService()
    }

    private val _serviceRefused = MutableStateFlow(false)

    /** The VM runs without its foreground service, so Android may kill it with the app at any time. */
    val serviceRefused: StateFlow<Boolean> = _serviceRefused.asStateFlow()

    /** (Re)starts the foreground service while the VM runs; Android refuses it from the background. */
    fun startService() {
        if (state.value != VmState.Running && state.value != VmState.Starting && _engine.value.state.value != VmState.Starting) return
        _serviceRefused.value = runCatching { app.startForegroundService(Intent(app, VmService::class.java)) }
            .onFailure { Log.w(TAG, "foreground service refused: ${it.message}") }
            .isFailure
    }

    /** The service reports that it runs in the foreground. */
    fun serviceStarted() {
        _serviceRefused.value = false
    }

    /** Stops the VM at once (its agent may be what's broken) and boots it into the boot menu. */
    fun restartWithBootMenu() {
        scope.launch {
            if (state.value == VmState.Running || state.value == VmState.Starting) {
                _engine.value.forceStop()
                state.first { it != VmState.Running && it != VmState.Starting }
            }
            start(bootMenu = true)
        }
    }

    /** Asks the guest to reboot; the engine boots it again (into the default generation). */
    override fun unmetRequirements(): List<Requirement> = _engine.value.requirements(app).filter { !it.satisfied }

    fun reboot() {
        scope.launch { control.request(Wire.TYPE_REBOOT) }
    }

    /** Graceful: the agent powers the guest off; a hard stop follows if it can't or doesn't in time. */
    fun stop() {
        if (_stopping.value) return
        _stopping.value = true
        scope.launch {
            try {
                val e = _engine.value
                // Without power, the guest outlives the app's stop, which only disconnects.
                val asked = e.capabilities.power && control.link.value is ControlChannel.Link.Up && control.request(Wire.TYPE_POWEROFF)
                if (asked) {
                    val down = withTimeoutOrNull(GRACEFUL_STOP_MS) { state.first { it != VmState.Running && it != VmState.Starting } }
                    if (down == null) {
                        Log.w(TAG, "guest still running ${GRACEFUL_STOP_MS / 1000}s after poweroff; stopping it hard")
                        e.forceStop()
                    }
                } else {
                    e.forceStop()
                }
            } finally {
                _stopping.value = false
            }
        }
    }

    /** The VM's own part of the main screen. */
    val appUi = AppUi(this, app, scope, parts::windowTitles, parts.setup)

    /** The main screen's state: the VM's and the features' contributions. */
    val ui = MainUi(scope, listOf(appUi) + parts.list.mapNotNull { it.ui }, parts.uiOrder)

    /** Debug builds, over adb: where scripted operations run, outliving the activity that started them. */
    val debugScope: CoroutineScope get() = scope

    /** Debug builds, over adb, on the main thread: the control dump, whose first line is the VM's; see [AppFeatures.debugDump]. */
    fun debugDump(only: Int?, lines: Int): List<String> = parts.debugDump(
        "state=${state.value} phase=${phase.value} link=${control.link.value} host=${control.config.value?.hostname}",
        _engine.value.launched,
        features.dump(),
        only,
        lines
    )

    /** Debug builds, over adb: see [AppFeatures.debugStats]. */
    fun debugStats(): String = parts.debugStats(_engine.value.launched)

    private companion object {
        const val TAG = "Vm"
        const val GRACEFUL_STOP_MS = 30_000L
        const val AGENT_LATE_MS = 120_000L
    }
}
