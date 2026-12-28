package dev.nickolaj.pocketnix.gui

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.SurfaceControl
import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.agent.GuiConfig
import dev.nickolaj.pocketnix.core.AppForeground
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.core.guestLifecycle
import dev.nickolaj.pocketnix.coreui.PageHost
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import org.json.JSONArray
import org.json.JSONObject

/**
 * The guest's GUI windows: coordinates the GUI link, protocol [GuiState], [GuiCatalogService], [GuiWindowRegistry],
 * [GuiRenderCoordinator], and [MonitorDock]. Owned by [GuiFeature], so windows outlive their activities and a reconnect.
 */
class GuiSession internal constructor(
    private val app: Context,
    appVersion: String,
    /** The active guest, whose app list, icons and app settings these are. */
    internal val guest: () -> GuestRecord,
    overrides: OverrideStore,
    /** What decodes the surfaces in video. */
    decoders: SurfaceDecoders,
    /** What unpacks commits' pixel data; asked for at the first commit, as GuiNative loads its library. */
    unpacker: () -> Unpacker,
    private val monitors: Monitors = AndroidMonitors(app, Handler(Looper.getMainLooper())),
    private val tasks: WindowTasks = AndroidWindowTasks(app) { guest().id },
    /** A canvas of a width and a height for a [still]. */
    stillCanvas: (Int, Int) -> StillCanvas = ::AndroidStillCanvas,
    monitorScreen: (GuiSession) -> MonitorScreen = { AndroidMonitorScreen(app, it) },
    /** When to ask again for a monitor that Android refused, and how long one that went is waited for. */
    timer: Timer = MainTimer("showing on a monitor"),
    /** Whether its guest is the one on screen. */
    inFront: () -> Boolean = { true },
    /** Runs a block on the main thread, later. */
    private val post: (Runnable) -> Unit = Handler(Looper.getMainLooper()).let { h -> { h.post(it) } }
) : GuiLink.Listener,
    GuiBackend,
    GuiLauncher,
    WindowSession,
    Closeable {
    constructor(app: Context, appVersion: String, guest: () -> GuestRecord, overrides: OverrideStore = PrefsOverrideStore(app, guest), inFront: () -> Boolean = { true }) :
        this(app, appVersion, guest, overrides, MediaCodecDecoders, { GuiNative }, inFront = inFront)

    override val launcher: GuiLauncher get() = this
    override val canMoveOut: Boolean get() = true
    override val canShowOnMonitor: Boolean get() = dock.attached.value != null
    override val closeEndsDesktop: Boolean get() = false
    override val drawsCursor: Boolean get() = true
    override val modifiers = GuestModifiers()

    // Single monitor guarding [state], [registry]'s popped/replaying/renderer fields, and [catalogService]'s askedIcons.
    private val lock = Any()
    private val state = GuiState()
    private val link = GuiLink(appVersion, this)
    private val main = Handler(Looper.getMainLooper())

    private val _ready = MutableStateFlow(false)

    /** The GUI stream is connected and its replay done. */
    override val ready: StateFlow<Boolean> = _ready.asStateFlow()

    @Volatile private var streamGuest = ""

    @Volatile private var started = false
    private val closed = AtomicBoolean(false)

    /** This guest's RAM is the app's to read, which the next [start] tells the compositor. */
    @Volatile var guestRam = false

    /** The next [start] offers VIDEO commits, for as many surfaces as decoders run at once. */
    @Volatile var videoEncoding = false

    /** The focused text input, and the `ime` serials of this connection. */
    @Volatile private var textInput = TextInputState.NONE
    private val imeSerial = AtomicInteger()

    /** The guest's keymap follows the physical keyboard's layout. */
    private val keyboardLayouts = KeyboardLayouts(app) { l -> if (link.connected) link.send(Gui.keyboardLayout(l.layout, l.variant)) }

    override val launches = Launches(link::send)

    /** Called on the main thread. */
    @Volatile override var requestFocus: (WindowKey, Boolean) -> Unit = { _, _ -> }

    /**
     * The user started the launch with this id ([launch]), whose window is to
     * get the focus if they stay where they are. Called on the main thread, in
     * the same turn as the start.
     */
    @Volatile var launched: (String) -> Unit = {}

    private val registry: GuiWindowRegistry = GuiWindowRegistry(
        app = app,
        lock = lock,
        state = state,
        tasks = tasks,
        main = main,
        guest = guest,
        streamGuest = { streamGuest },
        isReady = { _ready.value },
        send = link::send,
        requestFocus = { requestFocus },
        undock = { dock.undocked(it) },
        dockingOf = { dock.dockingOf(it) },
        monitorHasKeys = { dock.hasKeys() },
        onMain = ::onMain
    )

    private val catalogService: GuiCatalogService = GuiCatalogService(
        app = app,
        guest = guest,
        inFront = inFront,
        overrides = overrides,
        lock = lock,
        send = link::send,
        isConnected = { link.connected },
        onSettingsChanged = { onMain("app settings: windows") { for (v in registry.views.values) v.host?.settingsChanged() } },
        onAppsChanged = { onMain("app list: windows") { for (v in registry.views.values) v.host?.toplevelChanged() } }
    )

    private val monitorScreen = monitorScreen(this)

    private val dock: MonitorDock = MonitorDock(
        app = app,
        monitors = monitors,
        screen = this.monitorScreen,
        timer = timer,
        lock = lock,
        inApp = { id -> state.windows[id]?.takeIf { registry.views.containsKey(id) }?.let(registry::inApp) },
        isConnected = { link.connected },
        send = link::send,
        publish = registry::publish,
        popIn = registry::popIn,
        visible = { tasks.visible },
        bind = registry::bindMonitor,
        unbind = { registry.unbind(it, userClosed = false) },
        onMain = ::onMain
    )

    /** The monitor a window would show on; null with none attached. */
    internal val monitor: StateFlow<Monitor?> get() = dock.attached

    /** Whether to offer the person the monitor that's attached; not while the shell itself is on it, windows and all. */
    internal val offersMonitor: Flow<Boolean> = combine(dock.offers, dock.attached, this.monitorScreen.shellOn) { offers, m, shell -> offers && m != null && m.displayId != shell }

    private val renderCoordinator: GuiRenderCoordinator = GuiRenderCoordinator(
        app = app,
        lock = lock,
        state = state,
        decoders = decoders,
        unpackerProvider = unpacker,
        stillCanvas = stillCanvas,
        send = link::send,
        frameNs = { dock.frameNs },
        rendererOf = { id -> registry.views[id]?.renderer },
        windowIdOfRenderer = { r -> registry.views.values.firstOrNull { it.renderer === r }?.id },
        isWindowHostBound = { id, h -> registry.views[id]?.host === h },
        onMain = ::onMain
    )

    override val catalog: AppCatalog get() = catalogService.catalog
    override val shortcuts: AppShortcuts get() = catalogService.shortcuts
    override val appSettings: AppSettings get() = catalogService.appSettings
    override val stripWindows: StateFlow<List<GuiWindow>> get() = registry.stripWindows
    val windows: StateFlow<GuiWindows> get() = registry.windows

    private val displayListener: DisplayManager.DisplayListener?
    private val monitorSub: Closeable
    private val foregroundSub: Closeable

    /** Why the last connection ended: null for a stop. For tests. */
    @Volatile internal var lastError: Throwable? = null
        private set

    init {
        val dm = app.getSystemService(DisplayManager::class.java)
        displayListener = dm?.let {
            val l = object : DisplayManager.DisplayListener {
                override fun onDisplayChanged(displayId: Int) = guard("display change") {
                    if (displayId == Display.DEFAULT_DISPLAY) dock.sendOutput()
                }

                override fun onDisplayAdded(displayId: Int) {}
                override fun onDisplayRemoved(displayId: Int) {}
            }
            it.registerDisplayListener(l, main)
            l
        }
        monitorSub = monitors.listen({ dock.monitorAdded() }, dock::monitorChanged, dock::monitorGone)
        foregroundSub = AppForeground.process.onVisible { registry.launchPending() }
    }

    /** The module's GUI config; null (no config yet, or the VM is off) keeps the last one. */
    override fun config(c: GuiConfig?) = catalogService.config(c)

    /** Another guest is active: its app list, icons, app settings and shortcuts take over, and the old guest's launches end. */
    override fun guestChanged() {
        launches.guestChanged()
        catalogService.guestChanged()
        synchronized(lock) { registry.publish() }
    }

    /** Keeps the GUI stream connected through [dialer]; [hashes] has the compositor send content hashes to check. */
    override fun start(dialer: AgentDialer, hashes: Boolean) {
        started = true
        streamGuest = guest().id
        link.start(dialer, hashes, guestRam, if (videoEncoding) renderCoordinator.video.limit else 0)
    }

    /** Drops the stream; with [closeWindows] (the guest stopped, or turned GUI off) every window goes too. */
    override fun stop(closeWindows: Boolean) {
        if (!started && !closeWindows) return
        started = false
        link.stop()
        renderCoordinator.video.close()
        setReady(false)
        launches.disconnected()
        synchronized(lock) { forgetAcks() }
        if (closeWindows) {
            val ids = synchronized(lock) { state.windows.keys.toList() }
            for (id in ids) registry.closeWindow(id)
            synchronized(lock) {
                state.windows.clear()
                state.surfaces.clear()
                registry.publish()
            }
        }
    }

    /** Releases the session's listeners and render thread; idempotent. */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        stop(closeWindows = false)
        displayListener?.let { app.getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(it) }
        monitorSub.close()
        dock.close()
        monitorScreen.close()
        foregroundSub.close()
        renderCoordinator.shutdown()
    }

    // --- The link's thread ---

    override fun connected(hello: GuiMessage.Hello) {
        // What was sent while the link was down never arrived, and the compositor may be a new one.
        modifiers.unsure()
        setReady(false)
        renderCoordinator.video.open()
        launches.connected(hello.instance)
        val dropped = synchronized(lock) {
            catalogService.resetConnection()
            state.hello(hello).also {
                forgetAcks()
                registry.publish()
            }
        }
        for (w in dropped) registry.closeWindow(w.id)
        imeSerial.set(0)
        textInput(TextInputState.NONE)
        dock.sendOutput()
        catalogService.sendSettings(force = true)
        keyboardLayouts.current.let { link.send(Gui.keyboardLayout(it.layout, it.variant)) }
        for (v in registry.views.values) v.sent?.let { link.send(Gui.window(it)) }
    }

    override fun message(msg: GuiMessage) {
        when (msg) {
            is GuiMessage.Group -> renderCoordinator.applyGroup(msg)

            is GuiMessage.Toplevel -> {
                val new = synchronized(lock) {
                    val new = state.toplevel(msg).also {
                        if (it) registry.views[msg.id] = GuiWindowRegistry.View(msg.id, streamGuest, state.instance.orEmpty(), replaying = !_ready.value)
                    }
                    if (launches.toplevel(msg) != null) registry.views[msg.id]?.restored = false
                    if (!msg.isDialog) registry.publish()
                    new
                }
                if (msg.isDialog) return
                registry.views[msg.id]?.title = registry.titleOf(msg)
                if (new) registry.openWindow(msg.id) else onMain("window ${msg.id.u}: title") { registry.views[msg.id]?.host?.toplevelChanged() }
            }

            is GuiMessage.ToplevelRemoved -> {
                var gone: List<GuiState.Surface> = emptyList()
                val window = synchronized(lock) {
                    val window = msg.id in state.windows
                    gone = state.toplevelRemoved(msg.id)
                    if (!window && gone.isNotEmpty()) {
                        val t = SurfaceControl.Transaction()
                        for (s in gone) registry.views[s.window]?.renderer?.remove(t, s.id)
                        t.apply()
                    }
                    if (window) registry.publish()
                    window
                }
                renderCoordinator.video.forget(gone.map { it.id })
                if (window) registry.closeWindow(msg.id)
            }

            is GuiMessage.ToplevelRequest -> when (msg.request) {
                "minimize" -> onMain("window ${msg.id.u}: minimize") { registry.views[msg.id]?.host?.minimize() }
                "fullscreen", "unfullscreen" -> onMain("window ${msg.id.u}: ${msg.request}") { registry.setFullscreen(msg.id, msg.request == "fullscreen") }
            }

            is GuiMessage.Surface -> synchronized(lock) {
                val moved = state.surface(msg) ?: return@synchronized
                registry.views[moved]?.renderer?.let { r -> SurfaceControl.Transaction().also { r.remove(it, msg.id) }.apply() }
            }

            is GuiMessage.SurfaceRemoved -> {
                synchronized(lock) {
                    val s = state.surfaceRemoved(msg.id) ?: return@synchronized
                    registry.views[s.window]?.renderer?.let { r -> SurfaceControl.Transaction().also { r.remove(it, s.id) }.apply() }
                }
                renderCoordinator.video.forget(listOf(msg.id))
            }

            is GuiMessage.Cursor -> onMain("window ${msg.window.u}: cursor") { registry.setCursor(msg.window, msg.name) }

            GuiMessage.Ready -> {
                var dropped: List<GuiState.Surface> = emptyList()
                val windows = synchronized(lock) {
                    val (windows, surfaces) = state.ready()
                    dropped = surfaces
                    val t = SurfaceControl.Transaction()
                    for (s in surfaces) registry.views[s.window]?.renderer?.remove(t, s.id)
                    for (v in registry.views.values) {
                        val r = v.renderer ?: continue
                        guard("window ${v.id.u}: render") { r.render(t, state.surfaces.values.filter { it.window == v.id }, 0) }
                    }
                    t.apply()
                    registry.publish()
                    windows
                }
                renderCoordinator.video.forget(dropped.map { it.id })
                for (w in windows) registry.closeWindow(w.id)
                setReady(true)
                launches.ready(synchronized(lock) { state.windows.values.associate { it.toplevel.app to it.id } })
                registry.launchPending()
            }

            is GuiMessage.Apps -> catalogService.handleApps(msg)

            is GuiMessage.Icon -> catalogService.handleIcon(msg)

            is GuiMessage.LaunchStarted -> launches.started(msg.id)

            is GuiMessage.LaunchFailed -> {
                val l = launches.failed(msg) ?: return
                Log.i(TAG, "launch ${l.id} of ${l.app} failed: ${msg.reason} ${msg.message}")
                if (msg.reason == LaunchState.UNKNOWN) shortcuts.disable(l.app)
            }

            is GuiMessage.Activate -> {
                val l = launches.activate(msg)
                if (l == null || !registry.owners.containsKey(l.id)) onMain("window ${msg.window.u}: activate") { registry.raise(msg.window, byGuest = true) }
            }

            is GuiMessage.TextInput -> textInput(msg.state)

            is GuiMessage.Error -> Log.w(TAG, "compositor error: ${msg.message}")

            is GuiMessage.Hello -> throw GuiProtocolException("a second hello")
        }
    }

    override fun disconnected(error: Throwable?) {
        if (error == null && link.connected) return
        Log.i(TAG, "disconnected${error?.let { ": ${it.message}" } ?: ""}")
        setReady(false)
        textInput(TextInputState.NONE)
        launches.disconnected()
        renderCoordinator.hints.close()
        if (error != null) {
            lastError = error
            renderCoordinator.video.reset()
            synchronized(lock) { forgetAcks() }
        }
    }

    private fun textInput(s: TextInputState) {
        if (s == textInput) return
        textInput = s
        onMain("text input") { for (v in registry.views.values) v.host?.surface?.textInput(s) }
    }

    /** Under [lock]. */
    private fun forgetAcks() {
        for (w in state.windows.values) w.lastSeq = 0
        for (v in registry.views.values) v.renderer?.forgetAcks()
    }

    private fun presented(window: Int, seq: Int) {
        GuiStats.add("presentedSent")
        link.send(Gui.presented(window, seq))
    }

    private fun drawn(h: WindowHost, r: WindowRenderer) = onMain("window ${h.windowId.u}: first picture") {
        if (synchronized(lock) { registry.views[h.windowId]?.let { it.host === h && it.renderer === r } } == true) h.drawn()
    }

    private fun setReady(on: Boolean) {
        _ready.value = on
        synchronized(lock) {
            if (on) for (v in registry.views.values) v.replaying = false
            registry.publish()
        }
    }

    private fun onMain(what: String, block: () -> Unit) {
        post { guard(what, block) }
    }

    // --- Delegation to registry / render / catalog / dock ---

    override fun still(h: WindowHost, scale: Float, done: (Bitmap?) -> Unit) = renderCoordinator.still(h, scale, done)

    internal fun stillOf(id: Int, scale: Float): Still? = renderCoordinator.stillOf(id, scale)

    internal fun bind(h: WindowHost, taskId: Int, instance: String, id: Int): Boolean = registry.bind(h, taskId, instance, id)

    internal fun bindPage(h: WindowHost, id: Int, instance: String): Boolean = registry.bindPage(h, id, instance)

    internal fun unbind(h: WindowHost, userClosed: Boolean) = registry.unbind(h, userClosed)

    override fun popOut(id: Int) = registry.popOut(id)

    fun popIn(id: Int) = registry.popIn(id)

    /** The window itself, or while it's on a monitor, its trackpad: another docking, or the end of one, needs another view. */
    override fun pageView(context: Context, page: PageHost, window: GuiWindow): PageWindow = (dock.windowOf(window.docking)?.pad(context, page) ?: WindowPageView(context, this, window.id, page, window.instance)).also { it.view.tag = it }

    override fun release(view: android.view.View) {
        when (val page = view.tag) {
            is WindowPageView -> page.release()
            is PadPage -> page.release()
        }
    }

    internal fun own(id: String, a: GuiWindowActivity) = registry.own(id, a)

    internal fun disown(id: String, a: GuiWindowActivity) = registry.disown(id, a)

    internal fun bindLaunched(a: GuiWindowActivity, window: Int): Boolean = registry.bindLaunched(a, window)

    internal fun raise(window: Int, byGuest: Boolean = false) = registry.raise(window, byGuest)

    internal suspend fun awaitRaisable(window: Int, visible: Flow<Boolean>) = registry.awaitRaisable(window, visible)

    internal fun raiseLaunched(window: Int, opened: Boolean, watching: Boolean) = registry.raiseLaunched(window, opened, watching)

    override fun attach(h: WindowHost, parent: SurfaceControl, width: Int, height: Int) = guard("window ${h.windowId.u}: attach") {
        val id = h.windowId
        val r = synchronized(lock) {
            val v = registry.views[id]?.takeIf { it.host === h } ?: return@guard
            val t = SurfaceControl.Transaction()
            val old = v.renderer
            if (old != null && old.parent === parent) {
                old.resize(t, width, height)
                t.apply()
                return@guard
            }
            old?.destroy()
            WindowRenderer(parent, id, lock, ::presented, { renderCoordinator.redraw(it, first = false) }, { drawn(h, it) }).also {
                v.renderer = it
                it.resize(t, width, height)
                t.apply()
            }
        }
        renderCoordinator.redraw(r, first = true)
    }

    override fun detach(h: WindowHost) = guard("window ${h.windowId.u}: detach") {
        synchronized(lock) {
            val v = registry.views[h.windowId]?.takeIf { it.host === h } ?: return@guard
            v.renderer?.destroy()
            v.renderer = null
        }
    }

    override fun windowState(h: WindowHost, s: WindowState) {
        val v = registry.views[s.id]?.takeIf { it.host === h } ?: return
        if (v.sent == s) return
        v.sent = s
        link.send(Gui.window(s))
    }

    override fun send(frame: ByteArray) = link.send(frame)

    override fun nextImeSerial(): Int = imeSerial.incrementAndGet()

    override val currentTextInput: TextInputState get() = textInput

    override fun typedOn(deviceId: Int) = keyboardLayouts.typedOn(deviceId)

    override fun inputMode(id: Int): InputMode = inputInEffect(id)

    override fun presetScale(id: Int, density: Float): Float = density * appSettings.of(appKey(id)).size.factor

    override fun fitScale(id: Int, width: Int, height: Int, density: Float): Float {
        val t = synchronized(lock) { state.windows[id]?.toplevel }
        val factor = appSettings.of(catalogService.appKey(t)).size.factor
        val at = t?.scale ?: 0f
        return WindowFit.scale(
            density,
            factor,
            width,
            height,
            WindowFit.logical(t?.minWidth ?: 0, at),
            WindowFit.logical(t?.minHeight ?: 0, at)
        )
    }

    override fun contentSize(id: Int): Pair<Int, Int> = inputRead { state.windows[id]?.toplevel }?.let { it.width to it.height } ?: (0 to 0)

    override fun appKey(id: Int): String = catalogService.appKey(inputRead { state.windows[id]?.toplevel })

    override fun fullscreen(id: Int): Boolean = registry.views[id]?.fullscreen == true

    internal fun fullscreenChanged(id: Int, on: Boolean) {
        registry.views[id]?.fullscreen = on
    }

    override fun setFullscreen(id: Int, on: Boolean) = guard("window ${id.u}: full screen") { registry.setFullscreen(id, on) }

    override fun typing(id: Int): Boolean = textInput.isIn(id)

    override fun hasTouch(id: Int): Boolean = inputRead { state.windows[id]?.toplevel?.touch } == true

    private inline fun <T> inputRead(block: () -> T): T {
        if (!Looper.getMainLooper().isCurrentThread) return synchronized(lock, block)
        val asked = System.nanoTime()
        return synchronized(lock) {
            GuiStats.record("mainLockWait", System.nanoTime() - asked)
            block()
        }
    }

    override fun surfaceOf(id: Int): WindowSurface? = registry.views[id]?.host?.surface

    override fun requestClose(id: Int) = link.send(Gui.close(id))

    // --- Monitor docking ---

    internal fun monitorOf(id: Int): Monitor? = dock.monitorOf(id)

    override fun showOnMonitor(id: Int) = dock.showOnMonitor(id)

    override fun onMonitor(id: Int): Boolean = dock.monitorOf(id) != null

    override fun showOnPhone(id: Int) = guard("window ${id.u}: show on the phone") {
        val key = registry.keyOf(id).takeIf { onMonitor(id) } ?: return@guard
        // First, as with another app in front Android allows it only while something shows on the monitor.
        monitorScreen.toPhone()
        dock.undocked(id)
        dock.decline()
        requestFocus(key, false)
    }

    /** [MonitorDock.decline]. */
    internal fun declineMonitor() = dock.decline()

    override var monitorBars: Boolean
        get() = monitorScreen.bars
        set(v) {
            monitorScreen.bars = v
        }

    /** The key the shell knows window [id] by; null for one that's gone. */
    internal fun keyOf(id: Int): WindowKey? = registry.keyOf(id)

    // --- App launching ---

    fun openApp(entry: String, action: String = "", newWindow: Boolean = false, tell: Boolean = true): AppOpening {
        val reuse = !newWindow && action.isEmpty()
        val open = if (reuse) synchronized(lock) { state.windows.values.lastOrNull { it.toplevel.app == entry && registry.views[it.id]?.replaying != true }?.id } else null
        if (open != null) {
            registry.raise(open)
            return AppOpening.Raised(open)
        }
        val missing = app.guestLifecycle.startIfReady()
        return if (missing.isEmpty()) AppOpening.Launched(launch(entry, action, tell, reuse)) else AppOpening.Missing(missing)
    }

    private fun newestWindow(app: String): Int? = state.windows.values.lastOrNull { it.toplevel.app == app }?.id

    internal fun launch(app: String, action: String, tell: Boolean = true, reuse: Boolean = false): Launch {
        catalog.launched(app)
        shortcuts.update()
        val launch = synchronized(lock) { launches.start(app, action, reuse = reuse, open = if (reuse) newestWindow(app) else null) }
        if (tell) launched(launch.id)
        return launch
    }

    internal fun appOf(window: Int): AppEntry? = synchronized(lock) { catalogService.appOf(state.windows[window]?.toplevel) }

    override fun windowTitles(): List<String> = synchronized(lock) { state.windows.keys.toList() }.map(registry::title)

    override fun iconSize(large: Boolean): Int = catalogService.iconSize(large)

    internal fun title(id: Int): String = registry.title(id)

    override fun stats(): JSONObject = synchronized(lock) {
        val windows = JSONArray()
        for (w in state.windows.values) {
            val surfaces = JSONArray()
            for (s in state.surfaces.values.filter { it.window == w.id }) {
                surfaces.put(
                    JSONObject().put("id", s.id.u).put("role", s.role).put("width", s.content.width).put("height", s.content.height).put("video", s.content.video)
                )
            }
            windows.put(
                JSONObject().put("id", w.id.u).put("width", w.toplevel.width).put("height", w.toplevel.height)
                    .put("scale", w.toplevel.scale).put("sent", registry.views[w.id]?.sent?.toString()).put("surfaces", surfaces)
            )
        }
        GuiStats.json().put("frameNs", dock.frameNs).put("connected", link.connected).put("windows", windows)
    }

    override fun dump(): List<String> = synchronized(lock) {
        listOf(
            // The CLI's guiUp and dumpGUI read this line's start, after the dump's `gui `.
            "connected=${link.connected} ready=${_ready.value} instance=${state.instance} hashes ok=${renderCoordinator.hashesOk} bad=${renderCoordinator.hashesBad}",
            "apps=${catalog.apps.map { it.id }} recent=${catalog.recent.map { it.id }} " +
                "launches=${registry.owners.keys.map { "$it:${launches[it]?.state?.value}" }}"
        ) +
            state.windows.values.map { w ->
                val v = registry.views[w.id]
                val surfaces = state.surfaces.values.filter { it.window == w.id }
                    .joinToString(" ") { "${it.id.u}:${it.role}:${it.content.width}x${it.content.height}" }
                "window ${w.id.u} '${title(w.id)}' app=${w.toplevel.app} launch=${w.toplevel.launch} tab=${w.toplevel.tab} " +
                    "host=${v?.host?.javaClass?.simpleName} shown=${v?.renderer != null} " +
                    "settings=${appSettings.of(catalogService.appKey(w.toplevel))} min=${w.toplevel.minWidth}x${w.toplevel.minHeight}@${w.toplevel.scale} " +
                    "geometry=${w.toplevel.width}x${w.toplevel.height} zoom=${v?.host?.surface?.zoom?.let { "${it.scale}@${it.x},${it.y}" }} " +
                    "seq=${w.lastSeq.u} sent=${v?.sent} monitor=${monitorOf(w.id)?.displayId ?: "-"} surfaces=[$surfaces]"
            }
    }

    companion object {
        private const val TAG = "GuiSession"

        /**
         * Removes every window task, and once the first activity is created
         * every launch task but its own: at process start, those belong to a
         * dead session.
         */
        fun sweep(context: Context) {
            guard("sweeping window tasks") { GuiWindowActivity.removeTasks(context) { true } }
            AppForeground.process.onFirstCreated { activity ->
                for (t in activity.getSystemService(ActivityManager::class.java).appTasks) {
                    runCatching { if (GuiWindowActivity.isLaunchTask(t) && t.taskInfo.taskId != activity.taskId) t.finishAndRemoveTask() }
                }
            }
        }
    }
}

/** The window id in a task's base intent, or 0 for another kind of task. */
internal val ActivityManager.AppTask.windowId: Int
    get() = taskInfo.baseIntent.data?.let(GuiWindowActivity::parseWindow)?.id ?: 0

/** The guest id in a window task's base intent, defaulting to the local guest. */
internal val ActivityManager.AppTask.windowGuest: String
    get() = taskInfo.baseIntent.data?.let(GuiWindowActivity::parseWindow)?.guest ?: GuestRecord.LOCAL_ID

internal fun windowUri(instance: String, id: Int, guest: String = GuestRecord.LOCAL_ID): Uri = Uri.Builder().scheme(GuiWindowActivity.SCHEME).authority("window")
    .appendPath(instance).appendPath(id.u.toString())
    .apply { if (guest != GuestRecord.LOCAL_ID) appendQueryParameter("guest", guest) }
    .build()
