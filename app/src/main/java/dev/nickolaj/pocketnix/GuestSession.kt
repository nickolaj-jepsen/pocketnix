package dev.nickolaj.pocketnix

import android.content.Context
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import dev.nickolaj.pocketnix.agent.AgentException
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.GuestConfig
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.AppForeground
import dev.nickolaj.pocketnix.core.AppInfo
import dev.nickolaj.pocketnix.core.EngineCapabilities
import dev.nickolaj.pocketnix.core.FeatureUi
import dev.nickolaj.pocketnix.core.Features
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.GuestStore
import dev.nickolaj.pocketnix.core.LinkFailure
import dev.nickolaj.pocketnix.core.RemoteLinkStatus
import dev.nickolaj.pocketnix.core.Requirement
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.core.WindowKind
import dev.nickolaj.pocketnix.core.WorkspaceSummary
import dev.nickolaj.pocketnix.core.dirIn
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.core.peerText
import dev.nickolaj.pocketnix.core.runSuspendCatching
import dev.nickolaj.pocketnix.core.vmPhase
import dev.nickolaj.pocketnix.engine.ConsoleLog
import dev.nickolaj.pocketnix.engine.VmEngine
import dev.nickolaj.pocketnix.forward.OfferNotices
import dev.nickolaj.pocketnix.forward.PortRegistry
import dev.nickolaj.pocketnix.managed.ManagedFeature
import dev.nickolaj.pocketnix.notify.NotifyFeature
import dev.nickolaj.pocketnix.ui.shell.AppOpener
import dev.nickolaj.pocketnix.ui.shell.StripEvent
import dev.nickolaj.pocketnix.ui.shell.StripStore
import java.io.Closeable
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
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
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.scan
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * One host's live workspace and runtime: its own [ControlChannel], [AppFeatures], [Features],
 * warm [StripStore], and status flows, allowing multiple hosts to stay connected concurrently.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class GuestSession(
    val id: String,
    initialRecord: GuestRecord,
    parentScope: CoroutineScope,
    posted: CoroutineDispatcher,
    private val app: Context,
    appInfo: AppInfo,
    private val guestStore: GuestStore,
    vmSettings: Settings,
    prefs: (String) -> KnobPrefs,
    val console: ConsoleLog,
    private val active: ActiveGuest,
    sharedNotify: NotifyFeature,
    guestNotifications: GuestNotifications,
    portRegistry: PortRegistry,
    offerNotices: OfferNotices,
    private val vmHost: AppFeatureHost,
    private val appVisible: () -> Boolean,
    private val startIfReady: () -> List<Requirement>,
    private val onAgentUp: (GuestRecord, ControlChannel.Link.Up) -> Unit,
    private val onLocalConfig: (GuestConfig) -> Unit = {},
    /** [GuestStatus.unset], of the phone's own VM. */
    private val unset: StateFlow<Boolean> = MutableStateFlow(false),
    private val clock: () -> Long = SystemClock::elapsedRealtime
) : Closeable {
    val scope: CoroutineScope = CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]))

    private val local = id == GuestRecord.LOCAL_ID

    /** This host's record as saved in [guestStore], retaining its last known value while closing. */
    val record: StateFlow<GuestRecord> = guestStore.guests
        .map { list -> list.firstOrNull { it.id == id } }
        .runningValue(scope, initialRecord)

    val engine: StateFlow<VmEngine> = active.engineFlow(id)

    val capabilities: StateFlow<EngineCapabilities> = engine
        .map { it.capabilities }
        .stateIn(scope, SharingStarted.Eagerly, engine.value.capabilities)

    val state: StateFlow<VmState> = engine
        .flatMapLatest { it.state }
        .stateIn(scope, SharingStarted.Eagerly, engine.value.state.value)

    val stopping: StateFlow<Boolean> = active.stoppingOf(id)

    val control: ControlChannel = ControlChannel(scope, appInfo.helloName)

    private fun savedRecord(): GuestRecord = guestStore.find(id) ?: record.value

    val settings: Settings = vmSettings.of(::savedRecord)

    /** When this host's agent last came up on [clock]; null while down. */
    @Volatile
    var agentUpSince: Long? = null
        private set

    private val sessionFeatureHost = object : AppFeatureHost {
        override val capabilities: StateFlow<EngineCapabilities> get() = this@GuestSession.capabilities
        override val connection: Connection get() = active.connectionOf(id) ?: Connection(savedRecord(), engine.value)
        override fun connectionOf(guest: GuestRecord): Connection = active.connectionOf(guest.id) ?: connection
        override val checkpointAllocated: Long get() = vmHost.checkpointAllocated
        override val unattendedJob: Boolean get() = vmHost.unattendedJob
        override val disk: StateFlow<List<Requirement>> get() = vmHost.disk

        override fun setupNote(): String? = vmHost.setupNote()

        override fun connect() {
            startIfReady()
        }

        override fun reboot() = this@GuestSession.reboot()
    }

    val parts: AppFeatures = AppFeatures(
        app = app,
        scope = scope,
        appInfo = appInfo,
        settings = settings,
        guests = guestStore,
        console = console,
        control = control,
        prefs = prefs,
        host = sessionFeatureHost,
        dialer = { engine.value.dialer },
        guest = ::savedRecord,
        sharedNotify = sharedNotify,
        portRegistry = portRegistry,
        offerNotices = offerNotices,
        isFocused = { guestStore.active.value.id == id },
        guestNotifications = guestNotifications
    )

    val features: Features = Features(
        scope,
        parts.list,
        control,
        { engine.value.dialer },
        state.map { it == VmState.Running }.stateIn(scope, SharingStarted.Eagerly, state.value == VmState.Running),
        capabilities,
        record,
        appInfo,
        settings,
        AppForeground.process.visible
    ) { ev ->
        if (ev.optString("type") != Wire.TYPE_JOB_STATE) Log.i(TAG, "ignoring agent push ${peerText(ev.optString("type"))}")
    }

    val featureUis: List<FeatureUi> by lazy { parts.list.mapNotNull { it.ui } }

    val strip: StripStore by lazy {
        StripStore(
            scope,
            posted,
            featureUis.map { it.windows },
            featureUis.map { it.focusRequests },
            record,
            { guestId -> guestStore.find(guestId)?.dirIn(app.filesDir) },
            onFocused = { key ->
                val tabId = when (key?.kind) {
                    WindowKind.CONSOLE -> parts.tabs.console.id
                    WindowKind.TERMINAL -> key.id.toIntOrNull()
                    else -> null
                }
                parts.tabs.focusChanged(tabId)
                parts.gui.backends.front.value = key
            }
        )
    }

    val appOpener: AppOpener by lazy {
        parts.gui.backends.let { gui ->
            gui.wayland.launched = { strip.send(StripEvent.Launch(it)) }
            AppOpener(
                scope,
                strip.strip,
                strip::send,
                record,
                startIfReady,
                { appEntry, action, newWindow -> gui.wayland.openApp(appEntry, action, newWindow, tell = false) },
                gui.wayland.launches,
                gui::keyOf
            ) {
                gui.active.first { it.launcher == null }::open
            }
        }
    }

    private val _agentLate = MutableStateFlow(false)
    val agentLate: StateFlow<Boolean> = _agentLate.asStateFlow()

    /** The agent answered since the guest last started. */
    private val answered: StateFlow<Boolean> = combine(state, control.link, ::Pair)
        .scan(false) { before, (s, link) -> s == VmState.Running && (before || link is ControlChannel.Link.Up) }
        .stateIn(scope, SharingStarted.Eagerly, false)

    private val phase: Flow<VmPhase> = combine(state, control.link, stopping, combine(agentLate, answered, ::Pair), control.config) { s, link, stop, (late, answered), cfg ->
        vmPhase(s, link, stop, late, answered, cfg?.hostname)
    }

    private val linkFailure: Flow<LinkFailure?> = engine.flatMapLatest { (it as? RemoteLinkStatus)?.dialFailure ?: flowOf(null) }

    val status: StateFlow<GuestStatus> = combine(phase, unset, linkFailure, parts.setup) { phase, unset, failure, setup -> GuestStatus(phase, boots = local, unset, setup is ManagedFeature.Setup.Working, failure) }
        .stateIn(
            scope,
            SharingStarted.Eagerly,
            GuestStatus(vmPhase(state.value, control.link.value, stopping.value, agentLate.value, answered.value, control.config.value?.hostname), boots = local, unset.value)
        )

    init {
        scope.launch {
            engine.flatMapLatest { e -> e.state.map { e to it } }.collect { (e, s) ->
                if (e === engine.value) control.follow(s, e.dialer, boots = e.capabilities.power) { !e.capabilities.power && appVisible() }
            }
        }
        scope.launch {
            control.link.collect { link ->
                agentUpSince = if (link is ControlChannel.Link.Up) agentUpSince ?: clock() else null
            }
        }
        scope.launch {
            control.link.filterIsInstance<ControlChannel.Link.Up>().collect { up ->
                settings.agentSeen(up.features)
                onAgentUp(record.value, up)
            }
        }
        scope.launch {
            combine(state, control.link, engine) { s, link, e -> e.agentLateMs.takeIf { s == VmState.Running && link is ControlChannel.Link.Down } }
                .distinctUntilChanged()
                .collectLatest { lateMs ->
                    _agentLate.value = false
                    if (lateMs != null) {
                        delay(lateMs)
                        _agentLate.value = true
                    }
                }
        }
        if (local) {
            scope.launch {
                control.config.collect { cfg -> if (cfg != null) onLocalConfig(cfg) }
            }
        }
    }

    /** Asks this host's guest to reboot; its engine boots it again, into the default generation. */
    fun reboot() {
        fun tell(why: String?) = guard("saying why there's no reboot") { Toast.makeText(app, "${record.value.name} didn't reboot: $why", Toast.LENGTH_LONG).show() }
        // It may have gone while the question stood.
        if (control.link.value !is ControlChannel.Link.Up) return tell("it isn't answering")
        scope.launch {
            runSuspendCatching { control.call(JSONObject().put("type", Wire.TYPE_REBOOT)) }.onFailure { e ->
                Log.w(TAG, "reboot: ${e.message}")
                // Any other failure is mostly the link's end, which the reboot itself brings.
                if (e is AgentException) tell(e.message)
            }
        }
    }

    /** Current workspace summary of this host for the shell's overview and host switcher. */
    fun summary(focusedId: String): WorkspaceSummary {
        val s = strip.strip.value
        val entries = strip.entries.value
        val titles = s.shown.mapNotNull { col -> col.current?.key?.let { k -> entries[k]?.let { it.title.ifEmpty { it.app } } } }
        val attentionCount = s.shown.count { col ->
            col.windows.mapNotNull { it.key }.any { it != s.focusedKey && (it in s.unseen || entries[it]?.attention == true) }
        }
        return WorkspaceSummary(
            id = id,
            name = record.value.name,
            local = local,
            status = status.value,
            connected = state.value.up(),
            pages = s.shown.size,
            pageTitles = titles,
            attention = attentionCount,
            focused = id == focusedId
        )
    }

    override fun close() {
        control.stop()
        for (f in parts.list) runCatching { (f as? Closeable)?.close() }
        scope.cancel()
    }

    private companion object {
        const val TAG = "GuestSession"
    }
}

private fun <T> Flow<T?>.runningValue(scope: CoroutineScope, initial: T): StateFlow<T> {
    val state = MutableStateFlow(initial)
    scope.launch { collect { if (it != null) state.value = it } }
    return state.asStateFlow()
}
