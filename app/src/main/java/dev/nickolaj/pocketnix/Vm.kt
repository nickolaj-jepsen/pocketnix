package dev.nickolaj.pocketnix

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.util.Log
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.FontCache
import dev.nickolaj.pocketnix.agent.Forward
import dev.nickolaj.pocketnix.agent.GuestConfig
import dev.nickolaj.pocketnix.agent.GuestFiles
import dev.nickolaj.pocketnix.agent.Updates
import dev.nickolaj.pocketnix.agent.WakeHolder
import dev.nickolaj.pocketnix.audio.AudioFeature
import dev.nickolaj.pocketnix.audio.GuestAudio
import dev.nickolaj.pocketnix.core.AppForeground
import dev.nickolaj.pocketnix.core.AppInfo
import dev.nickolaj.pocketnix.core.Features
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.engine.AvfEngine
import dev.nickolaj.pocketnix.engine.BootMenu
import dev.nickolaj.pocketnix.engine.ConsoleLog
import dev.nickolaj.pocketnix.engine.DiskImage
import dev.nickolaj.pocketnix.engine.MemoryLimit
import dev.nickolaj.pocketnix.engine.TcpEngine
import dev.nickolaj.pocketnix.engine.VmEngine
import dev.nickolaj.pocketnix.engine.engineLine
import dev.nickolaj.pocketnix.files.AndroidClipboard
import dev.nickolaj.pocketnix.files.AndroidFiles
import dev.nickolaj.pocketnix.files.AndroidStarter
import dev.nickolaj.pocketnix.files.ClipboardFeature
import dev.nickolaj.pocketnix.files.FilesFeature
import dev.nickolaj.pocketnix.files.Opens
import dev.nickolaj.pocketnix.files.Transfers
import dev.nickolaj.pocketnix.forward.ForwardFeature
import dev.nickolaj.pocketnix.forward.ForwardOffers
import dev.nickolaj.pocketnix.forward.OfferNotifications
import dev.nickolaj.pocketnix.forward.PortForwards
import dev.nickolaj.pocketnix.gui.GuiSession
import dev.nickolaj.pocketnix.host.HostFeature
import dev.nickolaj.pocketnix.host.HostMonitor
import dev.nickolaj.pocketnix.host.HostStateSource
import dev.nickolaj.pocketnix.hostfs.HostFolderLinks
import dev.nickolaj.pocketnix.hostfs.HostFsFeature
import dev.nickolaj.pocketnix.hostfs.SafFolder
import dev.nickolaj.pocketnix.hostfs.SharedFolders
import dev.nickolaj.pocketnix.managed.AndroidManaged
import dev.nickolaj.pocketnix.managed.ManagedFeature
import dev.nickolaj.pocketnix.managed.ManagedPrefs
import dev.nickolaj.pocketnix.notify.NotifyFeature
import dev.nickolaj.pocketnix.service.SetupService
import dev.nickolaj.pocketnix.service.VmService
import dev.nickolaj.pocketnix.service.wakeHoldersOf
import dev.nickolaj.pocketnix.terminal.Tab
import dev.nickolaj.pocketnix.terminal.TabAlerts
import dev.nickolaj.pocketnix.terminal.Tabs
import dev.nickolaj.pocketnix.terminal.TerminalFeature
import dev.nickolaj.pocketnix.ui.TerminalActions
import java.io.File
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
import org.json.JSONObject

/**
 * The app's one VM and everything that lives with it. Owned by [PocketnixApp];
 * the foreground service keeps the process (and so this) alive while the VM runs.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Vm(private val app: Context) {
    // A failed coroutine logs instead of crashing the app, and with it the VM.
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, e -> Log.e(TAG, "coroutine failed", e) }
    )
    val settings = Settings(app)
    val console = ConsoleLog()
    private val appInfo = AppInfo(BuildConfig.VERSION_NAME, BuildConfig.DEBUG)
    private val appVersion = appInfo.helloName
    val control = ControlChannel(scope, appVersion)

    private val terminal = TerminalFeature(
        Tabs(app, console.backend(), appVersion).apply { alerts = TabAlerts(app) { control.config.value?.hostname } },
        FontCache(File(app.cacheDir, "fonts"), appVersion),
        control,
        { _engine.value.dialer },
        appVersion,
        settings.terminalColors,
        { settings.terminalColors = it },
        listOf(KnobRegistry.textSize, KnobRegistry.keepScreenOn)
    )

    /** See [TerminalFeature.tabs]. */
    val tabs: Tabs get() = terminal.tabs

    /** The guest's GUI windows, while its config turns GUI on. */
    val gui = GuiSession(app, appVersion)

    private val audio = AudioFeature(GuestAudio(appVersion), KnobRegistry.audio)

    private val avf by lazy { AvfEngine(app) }
    private val _engine = MutableStateFlow(pickEngine())
    val engine: StateFlow<VmEngine> = _engine.asStateFlow()
    val state: StateFlow<VmState> = _engine.flatMapLatest { it.state }.stateIn(scope, SharingStarted.Eagerly, VmState.Stopped)

    private val _stopping = MutableStateFlow(false)
    val stopping: StateFlow<Boolean> = _stopping.asStateFlow()

    private val forward = ForwardFeature(PortForwards(appVersion), OfferNotifications(app), scope)

    /** See [ForwardFeature.errors]. */
    val forwardErrors: StateFlow<List<String>> get() = forward.errors

    /** See [ForwardFeature.listeningForwards]. */
    fun listeningForwards(): List<Forward> = forward.listeningForwards()

    /** See [ForwardFeature.offers]. */
    val offers: StateFlow<ForwardOffers> get() = forward.offers

    /** See [TerminalFeature.typeface]. */
    val typeface: StateFlow<Typeface?> get() = terminal.typeface

    /** See [TerminalFeature.themeRevision]. */
    val themeRevision: StateFlow<Int> get() = terminal.themeRevision

    private val _agentLate = MutableStateFlow(false)

    /** The guest runs but its agent hasn't answered in [AGENT_LATE_MS]: maybe a generation that won't boot. */
    val agentLate: StateFlow<Boolean> = _agentLate.asStateFlow()

    /** What every status surface shows (see [vmPhase]). */
    val phase: StateFlow<VmPhase> =
        combine(state, control.link, stopping, agentLate, control.config) { s, link, stop, late, cfg -> vmPhase(s, link, stop, late, cfg?.hostname) }
            .stateIn(scope, SharingStarted.Eagerly, vmPhase(state.value, control.link.value, stopping.value, agentLate.value, control.config.value?.hostname))

    val updates: StateFlow<Updates?> get() = control.updates

    private val notifications = GuestNotifications(app) { control.config.value?.hostname }
    private val notify = NotifyFeature(notifications)
    private val opens = Opens(AppForeground.process.visible, AndroidStarter(app, notifications::notice)) { control.config.value?.hostname }
    private val filesFeature = FilesFeature(opens, appVersion, AndroidFiles(app))
    private val androidClipboard = AndroidClipboard(app)
    private val clipboard = ClipboardFeature(androidClipboard, appVersion)

    /** A guest's picks and saves, once the user answered the picker. */
    val transfers = Transfers(app, control, filesFeature::files)

    /** Links and shares from the terminal: see [TerminalActions]. */
    val terminalActions = TerminalActions(app, scope, opens, { control.config.value?.hostname }, ::listeningForwards, { offers.value.listening }, forward::forwardForLink) { path ->
        control.call(JSONObject().put("type", "resolve-path").put("path", path)).optString("path")
    }

    private val hostFeature = HostFeature(HostMonitor(app))

    /** The phone's network, power and timezone, watched while the agent is connected. */
    val host: HostStateSource get() = hostFeature.source

    private val wakeLocksAllowed = settings.flow(KnobRegistry.wakeLocks)

    /** Who the phone stays awake for (see [wakeHoldersOf]), or null. */
    val wakeHolders: StateFlow<List<WakeHolder>?> =
        combine(control.wake, control.link, state, wakeLocksAllowed) { wake, link, s, allowed ->
            wakeHoldersOf(wake, link is ControlChannel.Link.Up, s == VmState.Running, allowed)
        }.stateIn(scope, SharingStarted.Eagerly, null)

    /** The guest the app sets up and configures, when its module says it's one. */
    val managed = ManagedFeature(AndroidManaged(app) { SetupService.start(app) }, ManagedPrefs(app), appInfo, settings, KnobRegistry.releaseUrl, scope)

    /** Android folders mounted in the guest. */
    val sharedFolders = SharedFolders(app)
    private val hostFs = HostFsFeature(
        sharedFolders.folders,
        HostFolderLinks(control, appVersion) { SafFolder(app.contentResolver, android.net.Uri.parse(it.uri)) }
    )

    /** See [HostFsFeature.links]. */
    val hostFolders: HostFolderLinks get() = hostFs.links

    /** The features, attached while the agent is connected. */
    val features = Features(
        scope,
        listOf(hostFeature, terminal, forward, audio, notify, hostFs, filesFeature, clipboard, managed),
        control,
        { _engine.value.dialer },
        state.map { it == VmState.Running }.stateIn(scope, SharingStarted.Eagerly, state.value == VmState.Running),
        _engine.map { it.capabilities }.stateIn(scope, SharingStarted.Eagerly, _engine.value.capabilities),
        MutableStateFlow(LOCAL_GUEST).asStateFlow(),
        appInfo,
        settings,
        AppForeground.process.visible
    ) { ev -> Log.i(TAG, "ignoring agent push ${ev.optString("type")}") }

    init {
        gui.selectTab = tabs::selectWindow
        scope.launch { gui.tabWindows.collect { ws -> tabs.windowsChanged(ws.map { it.id }) } }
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
            // An agent restart keeps the windows; the reconnect's replay restores them. A stopped guest takes them along.
            combine(control.config, control.link, state) { cfg, link, s ->
                Triple(cfg?.gui?.enable == true, link is ControlChannel.Link.Up, s == VmState.Running)
            }.distinctUntilChanged().collect { (on, up, running) ->
                val dialer = _engine.value.dialer
                when {
                    !on || !running -> gui.stop(closeWindows = true)
                    up && dialer != null -> gui.start(dialer, settings.guiHashes)
                    else -> gui.stop(closeWindows = false)
                }
            }
        }
        scope.launch {
            // Only a config the agent sent says anything: none arrives while the VM is off.
            control.config.map { cfg -> cfg?.let { it.gui?.enable == true } }.distinctUntilChanged().collect { on ->
                if (on != null) gui.shortcuts.setLauncherEnabled(on)
            }
        }
        scope.launch { control.config.map { it?.gui }.distinctUntilChanged().collect { gui.config(it) } }
        scope.launch {
            // Kept for the next start: the GPU is fixed while the VM runs.
            control.config.map { it?.gpu }.distinctUntilChanged().collect { if (it != null) settings.guestGpu = it }
        }
    }

    private fun pickEngine(): VmEngine = if (settings.tcpBackend) {
        val (host, port) = settings.tcpAddress.split(":").let { it[0] to (it.getOrNull(1)?.toIntOrNull() ?: 9100) }
        TcpEngine(host, port)
    } else {
        avf
    }

    /** Re-reads the backend setting; only while stopped. */
    fun reloadEngine() {
        if (state.value == VmState.Running || state.value == VmState.Starting) return
        _engine.value = pickEngine()
    }

    /**
     * Boots the VM. With [bootMenu], systemd-boot shows its menu in the
     * console tab (see [BootMenu]), the way back from a generation that
     * won't boot.
     */
    fun start(bootMenu: Boolean = false) {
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
            tabs.select(tabs.console.id)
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
    fun reboot() {
        scope.launch { control.request("reboot") }
    }

    /** See [FilesFeature.files]. */
    fun files(): GuestFiles? = filesFeature.files()

    /**
     * Hands Android's clipboard, read on focus ([AndroidClipboard.seen]), to
     * the guest ([ClipboardFeature.offer]).
     */
    fun syncClipboard(clip: ClipData) {
        androidClipboard.seen(clip)?.let(clipboard::offer)
    }

    /** See [NotifyFeature.answer]. */
    fun answerNotification(id: Long, key: String?) = notify.answer(id, key)

    /** See [ForwardFeature.answerOffer]. */
    suspend fun answerOffer(port: Int, allow: Boolean) = forward.answerOffer(port, allow)

    /** See [ForwardFeature.forwardForLink]. */
    suspend fun forwardForLink(port: Int): Forward = forward.forwardForLink(port)

    /** See [ForwardFeature.answerOfferLater]. */
    fun answerOfferLater(port: Int, allow: Boolean) = forward.answerOfferLater(port, allow)

    /** See [FilesFeature.shareText]. */
    suspend fun shareText(text: String): String = filesFeature.shareText(text)

    /** The user's shell history for the command palette, newest first; empty while the agent can't be reached. */
    suspend fun history(): List<String> = runCatching {
        val h = control.call(JSONObject().put("type", "history").put("limit", HISTORY_LIMIT))
        val a = h.optJSONArray("entries") ?: return@runCatching emptyList()
        (0 until a.length()).map { a.getString(it) }
    }.onFailure { Log.w(TAG, "history: ${it.message}") }.getOrDefault(emptyList())

    /** Graceful: the agent powers the guest off; a hard stop follows if it can't or doesn't in time. */
    fun stop() {
        if (_stopping.value) return
        _stopping.value = true
        scope.launch {
            try {
                val e = _engine.value
                // Without power, the guest outlives the app's stop, which only disconnects.
                val asked = e.capabilities.power && control.link.value is ControlChannel.Link.Up && control.request("poweroff")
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

    /** See [TerminalFeature.openTab]. */
    fun openTab(profile: String? = null, command: String? = null): Tab? = terminal.openTab(profile, command)

    /** See [TerminalFeature.reopenTab]. */
    fun reopenTab(id: Int): Tab? = terminal.reopenTab(id)

    val config: StateFlow<GuestConfig?> get() = control.config

    /** Debug builds, over adb: where scripted operations run, outliving the activity that started them. */
    val debugScope: CoroutineScope get() = scope

    /** Debug builds, over adb: opens a tab once the agent is up and types [input] into it; returns its id. */
    suspend fun debugOpenTab(profile: String?, input: String, enter: Boolean): Int = withContext(Dispatchers.Main) {
        control.link.first { it is ControlChannel.Link.Up }
        val tab = openTab(profile?.takeIf { it.isNotEmpty() }) ?: error("the VM stopped")
        debugType(tab.id, input, enter)
        tab.id
    }

    /** See [TerminalFeature.debugType]. */
    fun debugType(id: Int, input: String, enter: Boolean) = terminal.debugType(id, input, enter)

    /**
     * Debug builds, over adb, on the main thread: the VM's state and [phase], the
     * terminal background and where it came from, what the last launch gave
     * the VM and the guest sound's stream, the features' lines, the updates'
     * log's last [lines], the last [lines] of every tab's transcript (only tab
     * [only]'s if given) and, for all tabs, the GUI windows.
     */
    fun debugDump(only: Int?, lines: Int): List<String> = buildList {
        add("state=${state.value} phase=${phase.value} link=${control.link.value} host=${control.config.value?.hostname}")
        add(terminal.themeLine())
        add("${engineLine(_engine.value.launched)} audio=${audio.status.name.lowercase()}")
        addAll(features.dump())
        for (line in managed.log(lines)) add("|log| $line")
        addAll(terminal.tabLines(only, lines))
        if (only == null) for (line in gui.dump()) add("gui $line")
    }

    /**
     * Debug builds, over adb: the GUI link's [GuiSession.stats] as JSON, with
     * the last launch's `guestRam` and `gpu` ([Launched]) once there is one.
     */
    fun debugStats(): String {
        val launched = _engine.value.launched
        return gui.stats().put("guestRam", launched?.guestRam).put("gpu", launched?.gpu).toString()
    }

    private companion object {
        const val TAG = "Vm"
        const val GRACEFUL_STOP_MS = 30_000L
        const val AGENT_LATE_MS = 120_000L
        const val HISTORY_LIMIT = 1000

        // Settings' guest: knob values and the active guest are the local one's.
        val LOCAL_GUEST = GuestRecord.Local("This phone", AvfEngine.ID)
    }
}
