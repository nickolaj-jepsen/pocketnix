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
import dev.nickolaj.pocketnix.core.R as CoreR
import dev.nickolaj.pocketnix.core.dirIn
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.core.guestLifecycle
import dev.nickolaj.pocketnix.coreui.PageHost
import java.io.Closeable
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject

/**
 * The guest's GUI windows: the one GUI stream while the guest has GUI on,
 * the windows and surfaces it describes, what shows each window (its own
 * task's [GuiWindowActivity], or the main screen's [TabWindowView]), the app
 * list and the launches. Owned by [GuiFeature], so windows outlive their
 * activities and a reconnect.
 */
class GuiSession internal constructor(
    private val app: Context,
    appVersion: String,
    /** The active guest, whose app list, icons and app settings these are. */
    private val guest: () -> GuestRecord,
    overrides: OverrideStore,
    /** What decodes the surfaces in video. */
    decoders: SurfaceDecoders,
    /** What unpacks commits' pixel data; asked for at the first commit, as GuiNative loads its library. */
    unpacker: () -> Unpacker,
    private val monitors: Monitors = AndroidMonitors(app, Handler(Looper.getMainLooper())),
    private val tasks: WindowTasks = AndroidWindowTasks(app),
    /** A canvas of a width and a height for a [still]. */
    private val stillCanvas: (Int, Int) -> StillCanvas = ::AndroidStillCanvas,
    /** Runs a block on the main thread, later. */
    private val post: (Runnable) -> Unit = Handler(Looper.getMainLooper()).let { h -> { h.post(it) } }
) : GuiLink.Listener,
    GuiBackend,
    GuiLauncher,
    WindowSession,
    Closeable {
    constructor(app: Context, appVersion: String, guest: () -> GuestRecord, overrides: OverrideStore = PrefsOverrideStore(app, guest)) :
        this(app, appVersion, guest, overrides, MediaCodecDecoders, { GuiNative })

    override val launcher: GuiLauncher get() = this
    override val canMoveOut: Boolean get() = true
    override val canShowOnMonitor: Boolean get() = monitors.first() != null
    override val closeEndsDesktop: Boolean get() = false
    override val drawsCursor: Boolean get() = true

    // Guards the state and the renderers; the link's thread, the render thread and the main thread take it.
    private val lock = Any()
    private val state = GuiState()
    private val link = GuiLink(appVersion, this)
    private val unpacker by lazy(unpacker)
    private val video: WindowVideo = WindowVideo(decoders, link::send, ::showVideo)

    /** The guest's app list and icons, kept for when the VM is off. */
    override val catalog = AppCatalog(catalogDir())
    override val launches = Launches(link::send)
    override val shortcuts = AppShortcuts(app, catalog, guest) { iconSize(large = true) }

    /** Each app's size preset and input mode: the module's, under the user's changes. */
    override val appSettings = AppSettings(overrides)

    // The factors the compositor last got on this connection.
    @Volatile private var sentFactors: Pair<Float, Map<String, Float>>? = null

    /** The guest's keymap follows the physical keyboard's layout. */
    private val keyboardLayouts = KeyboardLayouts(app) { l -> if (link.connected) link.send(Gui.keyboardLayout(l.layout, l.variant)) }

    // The focused text input, and the `ime` serials of this connection.
    @Volatile private var textInput = TextInputState.NONE
    private val imeSerial = AtomicInteger()

    // The splash waiting on each launch, by launch id.
    private val owners = ConcurrentHashMap<String, GuiWindowActivity>()

    // Icons asked for on this connection, under [lock]: each is answered once.
    private val askedIcons = HashSet<Pair<String, Int>>()

    private val _tabWindows = MutableStateFlow<List<WindowTab>>(emptyList())

    /** The windows shown as terminal tabs, in the order they mapped. */
    override val tabWindows: StateFlow<List<WindowTab>> = _tabWindows.asStateFlow()

    private val _windows = MutableStateFlow(GuiWindows(guest().id))

    /** Every window, and where it shows. One that comes with a replay is in it once the replay is over, with all the others. */
    val windows: StateFlow<GuiWindows> = _windows.asStateFlow()

    // The windows the user took out of the shell's strip, under [lock]; empty while [shell] is off.
    private val popped = HashSet<Int>()

    /**
     * Whether the main screen is the shell, whose strip has every window but
     * those [popOut] took out. Turned on, the windows with a task of their own
     * keep it; turned off, those without a terminal tab get one. Main thread
     * only; the link's thread reads it.
     */
    @Volatile var shell = false
        set(on) {
            if (field == on) return
            val before: Set<Int>
            val after: Set<Int>
            synchronized(lock) {
                before = state.windows.values.filter(::inApp).map { it.id }.toSet()
                if (on) popped += state.windows.keys.filter { it !in before && (views[it]?.taskId ?: -1) != -1 }
                field = on
                if (!on) popped.clear()
                publish()
                after = state.windows.values.filter(::inApp).map { it.id }.toSet()
            }
            for (id in after - before) {
                undocked(id)
                intoTab(id, new = false, moved = false)
            }
            for (id in before - after) outOfTab(id)
        }

    /**
     * With [shell] on, the guest activated a window in the strip: not the
     * user's choice, as [selectTab] is. Called on the main thread.
     */
    @Volatile var guestSelectTab: (Int) -> Unit = { selectTab(it) }

    /**
     * The user started the launch with this id ([launch]), whose window is to
     * get the focus if they stay where they are. Called on the main thread, in
     * the same turn as the start.
     */
    @Volatile var launched: (String) -> Unit = {}

    /** Selects a window's tab in the terminal screen; called on the main thread. */
    @Volatile override var selectTab: (Int) -> Unit = {}

    // Windows the user moved, whose `toplevel` echo hasn't come yet: the move shows them where they went.
    private val moving = ConcurrentHashMap.newKeySet<Int>()

    private val _ready = MutableStateFlow(false)

    /** The GUI stream is connected and its replay done. */
    override val ready: StateFlow<Boolean> = _ready.asStateFlow()
    private val main = Handler(Looper.getMainLooper())

    // Draws outside the link's thread: a window's first frame, and frames that waited for a buffer.
    private val renderThread = Executors.newSingleThreadExecutor { r -> Thread(r, "gui-render").apply { isDaemon = true } }

    // The link thread's commit work, against the display's frame interval as `output` last read it.
    private val hints = FrameHints(app)

    private class View(
        val id: Int,
        /** The guest and the compositor instance it's a window of. */
        val guest: String,
        val instance: String,
        /** The connection's replay brought it, and isn't over. */
        var replaying: Boolean
    ) {
        /** It was there before this connection, and no one here waited for it. */
        @Volatile var restored = replaying

        @Volatile var host: WindowHost? = null

        /** Under [lock], as [replaying] is. */
        var renderer: WindowRenderer? = null

        /** The last `window` message, re-sent on every connect; written on the main thread only. */
        @Volatile var sent: WindowState? = null

        @Volatile var title = ""

        /** The user closed its activity and the client was asked to close; written on the main thread only. */
        var closeAsked = false

        /** A launch's splash is about to show it, so it gets no activity of its own. */
        @Volatile var claimed = false

        /** The task of its last activity, to bring it forward; -1 for none. */
        @Volatile var taskId = -1

        /** Full screen as the client last asked or the user last set it, for a host that binds later. Main thread only. */
        var fullscreen = false
    }

    private val dock = MonitorDock(
        app = app,
        monitors = monitors,
        lock = lock,
        inApp = { id -> state.windows[id]?.let(::inApp) },
        isConnected = { link.connected },
        // The shell's strip is the app's own; a tab is the compositor's to change.
        canMoveOut = { shell || link.connected },
        send = link::send,
        moveOutOfTab = { id -> move(id, "") },
        activityOf = ::activity
    )

    // Concurrent so the main thread can read a window's fields without waiting for a commit to apply.
    private val views = ConcurrentHashMap<Int, View>()

    @Volatile private var started = false
    private val closed = AtomicBoolean(false)
    private val displayListener: DisplayManager.DisplayListener?
    private val monitorSub: Closeable
    private val foregroundSub: Closeable
    private var hashesOk = 0L
    private var hashesBad = 0L

    init {
        state.onHash = { surface, seq, expected, actual ->
            if (expected == actual) {
                hashesOk++
            } else {
                hashesBad++
                Log.e(TAG, "hash mismatch surface=${surface.u} seq=${seq.u}: compositor %016x, app %016x".format(expected, actual))
            }
        }
        // Rotation, display size and refresh rate changes all come as display changes. JVM tests have no service.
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
        monitorSub = monitors.listen(dock::monitorChanged, dock::monitorGone)
        foregroundSub = AppForeground.process.onVisible { launchPending() }
        appSettings.onChange = {
            sendSettings(force = false)
            onMain("app settings: windows") { for (v in views.values) v.host?.settingsChanged() }
        }
    }

    /** The module's GUI config; null (no config yet, or the VM is off) keeps the last one. */
    override fun config(c: GuiConfig?) = appSettings.config(c)

    /** Sends `settings` when the factors differ from what this connection has, or [force]d at its start. */
    private fun sendSettings(force: Boolean) {
        val f = appSettings.factors()
        if (!force && f == sentFactors) return
        sentFactors = f
        link.send(Gui.settings(f.first, f.second))
    }

    private fun catalogDir() = File(guest().dirIn(app.filesDir), "gui")

    /** Another guest is active: its app list, icons, app settings and shortcuts take over, and the old guest's launches end. */
    override fun guestChanged() {
        launches.guestChanged()
        catalog.moveTo(catalogDir())
        appSettings.reload()
        shortcuts.update()
        synchronized(lock) { publish() }
    }

    // The guest the stream goes to: the active one can change before the link's thread is done with it.
    @Volatile private var streamGuest = ""

    /** This guest's RAM is the app's to read, which the next [start] tells the compositor. */
    @Volatile var guestRam = false

    /** The next [start] offers VIDEO commits, for as many surfaces as decoders run at once. */
    @Volatile var videoEncoding = false

    /** Keeps the GUI stream connected through [dialer]; [hashes] has the compositor send content hashes to check. */
    override fun start(dialer: AgentDialer, hashes: Boolean) {
        started = true
        streamGuest = guest().id
        link.start(dialer, hashes, guestRam, if (videoEncoding) video.limit else 0)
    }

    /** Drops the stream; with [closeWindows] (the guest stopped, or turned GUI off) every window goes too. */
    override fun stop(closeWindows: Boolean) {
        if (!started && !closeWindows) return
        started = false
        link.stop()
        video.close()
        setReady(false)
        launches.disconnected()
        synchronized(lock) { forgetAcks() }
        if (closeWindows) {
            val ids = synchronized(lock) { state.windows.keys.toList() }
            for (id in ids) closeWindow(id)
            synchronized(lock) {
                state.windows.clear()
                state.surfaces.clear()
                publish()
            }
        }
    }

    /** Releases the session's listeners and render thread; idempotent. */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        stop(closeWindows = false)
        displayListener?.let { app.getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(it) }
        monitorSub.close()
        foregroundSub.close()
        renderThread.shutdownNow()
    }

    // --- The link's thread ---

    override fun connected(hello: GuiMessage.Hello) {
        setReady(false)
        // Each connection's encoders start over, and its seqs too.
        video.open()
        launches.connected(hello.instance)
        val dropped = synchronized(lock) {
            askedIcons.clear()
            state.hello(hello).also {
                forgetAcks()
                // A window still in its tab lost its move out of it with the last connection, and one docked as the guest stopped is gone.
                dock.pruneAfterHello()
                publish()
            }
        }
        for (w in dropped) closeWindow(w.id)
        imeSerial.set(0)
        textInput(TextInputState.NONE)
        dock.sendOutput()
        sendSettings(force = true)
        keyboardLayouts.current.let { link.send(Gui.keyboardLayout(it.layout, it.variant)) }
        for (v in views.values) v.sent?.let { link.send(Gui.window(it)) }
    }

    override fun message(msg: GuiMessage) {
        when (msg) {
            is GuiMessage.Group -> {
                val start = System.nanoTime()
                // Decoding is the slow part, and needs no state: keep it out of the lock.
                val g = GuiMessage.Group(msg.commits.map { c -> c.unpacked(unpacker) { link.send(Gui.released(it)) } })
                val unpacked = System.nanoTime()
                val epochs = synchronized(lock) {
                    val locked = System.nanoTime()
                    state.apply(g)
                    val applied = System.nanoTime()
                    render(g, start)
                    GuiStats.add("lockWaitNs", locked - unpacked)
                    GuiStats.add("applyNs", applied - locked)
                    GuiStats.add("renderNs", System.nanoTime() - applied)
                    g.commits.map { state.surfaces[it.surface]?.content?.videoEpoch ?: 0L }
                }
                // Once the state has checked them, and outside the lock, which a buffer's release takes.
                for ((i, c) in g.commits.withIndex()) video.applied(c, epochs[i])
                val work = System.nanoTime() - start
                GuiStats.add("groups")
                GuiStats.add("commits", msg.commits.size.toLong())
                GuiStats.add("decodeNs", unpacked - start)
                GuiStats.add("wireBytes", msg.commits.sumOf { it.data.size.toLong() })
                GuiStats.add("pixelBytes", msg.commits.filter { it.buffer && !it.video }.sumOf { it.pixelBytes })
                countEncodings(msg.commits)
                GuiStats.record("groupWork", work)
                hints.report(work, dock.frameNs, unpacker.helpers())
            }

            is GuiMessage.Toplevel -> {
                var oldTab: String? = null
                val inShell: Boolean
                val new = synchronized(lock) {
                    inShell = shell
                    if (!msg.isDialog) oldTab = state.windows[msg.id]?.toplevel?.tab
                    val new = state.toplevel(msg).also {
                        if (it) views[msg.id] = View(msg.id, streamGuest, state.instance.orEmpty(), replaying = !_ready.value)
                    }
                    val ended = launches.toplevel(msg)
                    if (ended != null) views[msg.id]?.restored = false
                    // Its splash binds it once it sees the launch end; see disown for a splash that's gone.
                    if (new && !inShell && ended != null && owners.containsKey(ended.id)) views[msg.id]?.claimed = true
                    if (!msg.isDialog) publish()
                    new
                }
                if (msg.isDialog) return
                views[msg.id]?.title = title(msg)
                val retabbed = new || oldTab != msg.tab
                // Only the echo that moves it ends a move; a title change may come first.
                val moved = retabbed && moving.remove(msg.id)
                if (msg.tab.isNotEmpty() && retabbed && !inShell) undocked(msg.id)
                when {
                    // In the shell the tab only says who started it.
                    inShell && new -> openWindow(msg.id)

                    inShell -> toplevelChanged(msg.id)

                    msg.tab.isNotEmpty() && retabbed -> intoTab(msg.id, new = new, moved = moved)

                    msg.tab.isEmpty() && !oldTab.isNullOrEmpty() -> outOfTab(msg.id)

                    !new -> toplevelChanged(msg.id)

                    views[msg.id]?.claimed != true -> openWindow(msg.id)
                }
            }

            is GuiMessage.ToplevelRemoved -> {
                var gone: List<GuiState.Surface> = emptyList()
                val window = synchronized(lock) {
                    val window = msg.id in state.windows
                    gone = state.toplevelRemoved(msg.id)
                    if (!window && gone.isNotEmpty()) {
                        // A dialog: its layers leave its window, which stays.
                        val t = SurfaceControl.Transaction()
                        for (s in gone) views[s.window]?.renderer?.remove(t, s.id)
                        t.apply()
                    }
                    if (window) publish()
                    window
                }
                video.forget(gone.map { it.id })
                if (window) closeWindow(msg.id)
            }

            is GuiMessage.ToplevelRequest -> when (msg.request) {
                "minimize" -> onMain("window ${msg.id.u}: minimize") { views[msg.id]?.host?.minimize() }

                "fullscreen", "unfullscreen" -> onMain("window ${msg.id.u}: ${msg.request}") {
                    val v = views[msg.id] ?: return@onMain
                    v.fullscreen = msg.request == "fullscreen"
                    v.host?.fullscreen(v.fullscreen)
                }
            }

            is GuiMessage.Surface -> synchronized(lock) {
                val moved = state.surface(msg) ?: return@synchronized
                views[moved]?.renderer?.let { r -> SurfaceControl.Transaction().also { r.remove(it, msg.id) }.apply() }
            }

            is GuiMessage.SurfaceRemoved -> {
                synchronized(lock) {
                    val s = state.surfaceRemoved(msg.id) ?: return@synchronized
                    views[s.window]?.renderer?.let { r -> SurfaceControl.Transaction().also { r.remove(it, s.id) }.apply() }
                }
                video.forget(listOf(msg.id))
            }

            is GuiMessage.Cursor -> onMain("window ${msg.window.u}: cursor") { views[msg.window]?.host?.cursor(msg.name) }

            GuiMessage.Ready -> {
                var dropped: List<GuiState.Surface> = emptyList()
                val windows = synchronized(lock) {
                    val (windows, surfaces) = state.ready()
                    dropped = surfaces
                    val t = SurfaceControl.Transaction()
                    for (s in surfaces) views[s.window]?.renderer?.remove(t, s.id)
                    // The replay sends no commit for a surface without a buffer: hide what it showed before.
                    for (v in views.values) {
                        val r = v.renderer ?: continue
                        guard("window ${v.id.u}: render") { r.render(t, state.surfaces.values.filter { it.window == v.id }, 0) }
                    }
                    t.apply()
                    publish()
                    windows
                }
                video.forget(dropped.map { it.id })
                for (w in windows) closeWindow(w.id)
                setReady(true)
                launches.ready(synchronized(lock) { state.windows.values.associate { it.toplevel.app to it.id } })
                launchPending()
            }

            is GuiMessage.Apps -> {
                val change = catalog.update(msg.apps)
                if (change.changed) Log.i(TAG, "app list: ${msg.apps.size} entries, ${change.added.size} new, ${change.gone.size} gone")
                shortcuts.update()
                requestIcons()
                // A toplevel's icon comes from its entry.
                onMain("app list: windows") { for (v in views.values) v.host?.toplevelChanged() }
            }

            is GuiMessage.Icon -> {
                catalog.storeIcon(msg.key, msg.size, msg.png)
                shortcuts.update()
            }

            is GuiMessage.LaunchStarted -> launches.started(msg.id)

            is GuiMessage.LaunchFailed -> {
                val l = launches.failed(msg) ?: return
                Log.i(TAG, "launch ${l.id} of ${l.app} failed: ${msg.reason} ${msg.message}")
                if (msg.reason == LaunchState.UNKNOWN) shortcuts.disable(l.app)
            }

            is GuiMessage.Activate -> {
                val l = launches.activate(msg)
                // A launch's splash handles its own activation.
                if (l == null || !owners.containsKey(l.id)) onMain("window ${msg.window.u}: activate") { raise(msg.window, byGuest = true) }
            }

            is GuiMessage.TextInput -> textInput(msg.state)

            is GuiMessage.Error -> Log.w(TAG, "compositor error: ${msg.message}")

            is GuiMessage.Hello -> throw GuiProtocolException("a second hello")
        }
    }

    override fun disconnected(error: Throwable?) {
        // A stopped link's end may come after the next link's hello, and says nothing of that one.
        if (error == null && link.connected) return
        Log.i(TAG, "disconnected${error?.let { ": ${it.message}" } ?: ""}")
        setReady(false)
        // Sessions are per connection: the IME's edits would go nowhere.
        textInput(TextInputState.NONE)
        launches.disconnected()
        hints.close()
        // Null is a stop, which forgot them and its decoders already, and may come after the next link's hello.
        if (error != null) {
            lastError = error
            video.reset()
            synchronized(lock) { forgetAcks() }
        }
    }

    /** Why the last connection ended: null for a stop. For tests. */
    @Volatile internal var lastError: Throwable? = null
        private set

    /** The focused text input changed: every shown window hears of it, on the main thread. */
    private fun textInput(s: TextInputState) {
        if (s == textInput) return
        textInput = s
        onMain("text input") { for (v in views.values) v.host?.surface?.textInput(s) }
    }

    /**
     * Under [lock]: a commit seq means something on its own connection only,
     * so no ack, held back or committed but not yet sent, may reach the next.
     */
    private fun forgetAcks() {
        for (w in state.windows.values) w.lastSeq = 0
        for (v in views.values) v.renderer?.forgetAcks()
    }

    /** Under [lock]: one group, received at [receivedNs], into one transaction, acknowledged per window once shown. */
    private fun render(group: GuiMessage.Group, receivedNs: Long) {
        var t: SurfaceControl.Transaction? = null
        for (window in group.commits.map { it.window }.distinct()) {
            val r = views[window]?.renderer ?: continue
            val tx = t ?: SurfaceControl.Transaction().also { t = it }
            val surfaces = group.commits.filter { it.window == window }.mapNotNull { state.surfaces[it.surface] }
            // A renderer failing is no reason to drop the connection, and so every window's content.
            guard("window ${window.u}: render") { r.render(tx, surfaces, state.windows[window]?.lastSeq ?: 0, receivedNs) }
        }
        t?.apply()
    }

    /** On a decoder's thread: [p] shows on [surface]'s layer, if it's still the surface's picture at [epoch] from [decoder] and a view shows its window. */
    private fun showVideo(surface: Int, epoch: Long, decoder: Long, p: Picture) = guard("surface ${surface.u}: picture") {
        var taken = false
        try {
            taken = showTaken(surface, epoch, decoder, p)
        } finally {
            // A transaction that took the picture gives it back itself.
            if (!taken) p.release(null)
        }
    }

    private fun showTaken(surface: Int, epoch: Long, decoder: Long, p: Picture): Boolean = synchronized(lock) {
        // The state applies a commit before its decoder changes: the size tells a picture of the one before.
        val s = state.surfaces[surface]?.takeIf {
            it.content.video && it.content.videoEpoch == epoch && video.shows(surface, decoder, it.content.width, it.content.height)
        }
        val r = s?.let { views[it.window]?.renderer }
        if (s == null || r == null) return@synchronized false
        val t = SurfaceControl.Transaction()
        r.showVideo(t, s, p)
        t.apply()
        true
    }

    private fun presented(window: Int, seq: Int) {
        GuiStats.add("presentedSent")
        link.send(Gui.presented(window, seq))
    }

    /** [h] hears of [r]'s first picture, unless another host or layer shows the window by now. */
    private fun drawn(h: WindowHost, r: WindowRenderer) = onMain("window ${h.windowId.u}: first picture") {
        if (synchronized(lock) { views[h.windowId]?.let { it.host === h && it.renderer === r } } == true) h.drawn()
    }

    /**
     * Draws every surface of the window [r] shows, on the render thread:
     * its [first] frame, acknowledging the window's commits so far, or else
     * what it deferred for want of a buffer.
     */
    private fun redraw(r: WindowRenderer, first: Boolean) = renderThread.execute {
        guard("redraw") {
            synchronized(lock) {
                val v = views.values.firstOrNull { it.renderer === r } ?: return@guard
                if (!first && !r.behind) return@guard
                val t = SurfaceControl.Transaction()
                r.render(t, state.surfaces.values.filter { it.window == v.id }, if (first) state.windows[v.id]?.lastSeq ?: 0 else 0)
                t.apply()
            }
        }
    }

    override fun still(h: WindowHost, scale: Float, done: (Bitmap?) -> Unit) {
        val id = h.windowId
        val asked = views[id]?.host === h && guard("window ${id.u}: still", false) {
            renderThread.execute {
                val picture = guard("window ${id.u}: still", null) {
                    synchronized(lock) { stillOf(id, scale) }?.let { s ->
                        try {
                            s.draw(stillCanvas)
                        } finally {
                            synchronized(lock) { s.giveBack() }
                        }
                    }
                }
                onMain("window ${id.u}: still") { done(picture) }
            }
            true
        }
        if (!asked) done(null)
    }

    /** Under [lock], as giving it back is. */
    internal fun stillOf(id: Int, scale: Float): Still? {
        val t = state.windows[id]?.toplevel ?: return null
        return Still.of(t.width, t.height, state.surfaces.values.filter { it.window == id }, scale)
    }

    // --- Windows ---

    /** Under [lock]: whether [w] shows in the main screen, as a terminal's tab or in the shell's strip, and not in a task of its own. */
    private fun inApp(w: GuiState.Window): Boolean = if (shell) w.id !in popped else w.toplevel.tab.isNotEmpty()

    private fun inApp(id: Int): Boolean = synchronized(lock) { state.windows[id]?.let(::inApp) } == true

    /**
     * Opens the toplevel's Android window, unless it shows in the main
     * screen: directly while a pocketnix window is visible, else through a
     * notification, which one that's new in the shell's strip gets too.
     */
    private fun openWindow(id: Int) = onMain("window ${id.u}: open") {
        val v = views[id] ?: return@onMain
        if (v.host != null || v.claimed) return@onMain
        if (inApp(id)) {
            if (shell && !tasks.visible && !v.restored) tasks.notify(v.instance, id, title(id), inApp = true)
            return@onMain
        }
        val instance = synchronized(lock) { state.instance?.takeIf { id in state.windows } } ?: return@onMain
        if (tasks.visible) {
            Log.i(TAG, "window ${id.u}: opening")
            tasks.open(instance, id)
        } else {
            Log.i(TAG, "window ${id.u}: no pocketnix window is visible; posting a notification")
            tasks.notify(instance, id, title(id), inApp = false)
        }
    }

    /**
     * Opens every window that has neither an activity nor a task, as when it
     * mapped while nothing of pocketnix showed and its notification was
     * denied or dismissed. A window whose activity Android destroyed keeps
     * its task, and Recents brings it back.
     */
    private fun launchPending() = onMain("launching waiting windows") {
        if (!tasks.visible) return@onMain
        val ids = synchronized(lock) {
            state.windows.values.filterNot(::inApp).map { it.id }
                .filter { id -> views[id]?.let { it.host == null && !it.closeAsked && !it.claimed } == true }
        }
        for (id in ids) if (!tasks.has(id, views[id]?.taskId ?: -1)) openWindow(id)
    }

    /** Takes the window off screen and out of Recents, its activity or not. */
    private fun closeWindow(id: Int) {
        val v = synchronized(lock) {
            views.remove(id)?.also {
                it.renderer?.destroy()
                it.renderer = null
            }
        }
        undocked(id)
        onMain("window ${id.u}: close") {
            tasks.unnotify(id)
            val h = v?.host
            if (h != null) h.dismiss() else tasks.remove(id, v?.taskId ?: -1)
        }
    }

    /** Under [lock]: the windows changed, where they show, or what's known of them. */
    private fun publish() {
        // An id can come back for another window.
        popped.retainAll(state.windows.keys)
        val ready = _ready.value
        val host = guest().id
        val (inApp, ownTask) = state.windows.values.partition(::inApp)
        fun told(w: GuiState.Window) = ready || views[w.id]?.replaying != true
        _tabWindows.value = inApp.map(::tab)
        _windows.value = GuiWindows(
            host,
            inApp.filter(::told).map(::tab),
            ownTask.filter(::told).map(::tab),
            // A link to the guest before this one says nothing of this one's.
            complete = ready && streamGuest == host
        )
    }

    private fun tab(w: GuiState.Window): WindowTab {
        val v = views[w.id]
        return WindowTab(
            w.id,
            w.toplevel.tab,
            title(w.toplevel),
            app = w.toplevel.app,
            launch = w.toplevel.launch,
            host = v?.guest.orEmpty(),
            instance = v?.instance.orEmpty(),
            restored = v?.restored == true
        )
    }

    private fun setReady(on: Boolean) {
        // Outside the lock: on the main thread, who collects it runs inside the assignment.
        _ready.value = on
        synchronized(lock) {
            if (on) for (v in views.values) v.replaying = false
            publish()
        }
    }

    private fun toplevelChanged(id: Int) = onMain("window ${id.u}: title") { views[id]?.host?.toplevelChanged() }

    /**
     * Window [id] now shows in the main screen: its own task goes, without
     * the client hearing of it. A [new] window (a terminal just started it)
     * gets its tab selected; one the user [moved] also brings the main
     * screen forward.
     */
    private fun intoTab(id: Int, new: Boolean, moved: Boolean) = onMain("window ${id.u}: into a tab") {
        tasks.unnotify(id)
        val v = views[id] ?: return@onMain
        when (val h = v.host) {
            null -> tasks.remove(id, v.taskId)
            is TabWindowView -> {}
            else -> h.dismiss()
        }
        v.taskId = -1
        if (moved) {
            showTab(id)
        } else if (new) {
            selectTab(id)
        }
    }

    /** Window [id] left the main screen for a task of its own. */
    private fun outOfTab(id: Int) = onMain("window ${id.u}: out of its tab") {
        (views[id]?.host as? TabWindowView)?.release()
        openWindow(id)
    }

    /** Has [select] show window [id] in the main screen, and brings that forward, while Android lets pocketnix. */
    private fun showTab(id: Int, select: (Int) -> Unit = selectTab) {
        select(id)
        if (tasks.visible) tasks.showMainScreen()
    }

    private fun onMain(what: String, block: () -> Unit) {
        post { guard(what, block) }
    }

    // --- From GuiWindowActivity, on the main thread ---

    /** Binds [h], in task [taskId], to toplevel [id] of [instance]; false when that window is gone or shows in the main screen. */
    internal fun bind(h: WindowHost, taskId: Int, instance: String, id: Int): Boolean = guard("window ${id.u}: bind", false) {
        if (!bindHost(h, id) { instance == state.instance && !inApp(it) }) return@guard false
        views[id]?.taskId = taskId
        true
    }

    /** Binds a view in the main screen to window [id] of [instance], null for any; false when that window is gone or has a task of its own. */
    internal fun bindTab(h: WindowHost, id: Int, instance: String? = null): Boolean = guard("window ${id.u}: bind a tab", false) {
        if (!bindHost(h, id) { (instance == null || instance == state.instance) && inApp(it) }) return@guard false
        // Later: a page is still being made here, and the strip has yet to get it.
        onMain("window ${id.u}: full screen") { views[id]?.takeIf { it.host === h }?.let { h.fullscreen(it.fullscreen) } }
        true
    }

    /** Makes [h] what shows window [id], if [ok] for the window; the host it had stops showing it. */
    private inline fun bindHost(h: WindowHost, id: Int, ok: (GuiState.Window) -> Boolean): Boolean {
        val previous = synchronized(lock) {
            val w = state.windows[id] ?: return false
            if (!ok(w)) return false
            val v = views[id] ?: return false
            v.host.also { v.host = h }
        }
        views[id]?.closeAsked = false
        previous?.takeIf { it !== h }?.dismiss()
        tasks.unnotify(id)
        return true
    }

    /** The host is gone; [userClosed] (not unmapped by the guest) asks the client to close, and relaunches the window if it stays. */
    internal fun unbind(h: WindowHost, userClosed: Boolean) = guard("window ${h.windowId.u}: unbind") {
        val id = h.windowId
        val v = views[id] ?: return@guard
        synchronized(lock) {
            if (v.host !== h) return@guard
            v.host = null
            v.renderer?.destroy()
            v.renderer = null
        }
        hide(v)
        if (!userClosed) return@guard
        undocked(id)
        v.closeAsked = true
        link.send(Gui.close(id))
        // The client may keep it (an unsaved document): bring it back.
        main.postDelayed({
            guard("window ${id.u}: relaunch") {
                v.closeAsked = false
                val stays = synchronized(lock) { state.windows.containsKey(id) } && views[id]?.let { it.host == null } == true
                if (stays) openWindow(id)
            }
        }, RELAUNCH_MS)
    }

    // A host finishing for an earlier window of the same id (a remap, a new
    // compositor instance) still gets callbacks: only the bound one speaks for the window.

    /** [h]'s surface is [width] × [height] under [parent]: show the window's layers there. */
    override fun attach(h: WindowHost, parent: SurfaceControl, width: Int, height: Int) = guard("window ${h.windowId.u}: attach") {
        val id = h.windowId
        val r = synchronized(lock) {
            val v = views[id]?.takeIf { it.host === h } ?: return@guard
            val t = SurfaceControl.Transaction()
            val old = v.renderer
            if (old != null && old.parent === parent) {
                old.resize(t, width, height)
                t.apply()
                return@guard
            }
            old?.destroy()
            WindowRenderer(parent, id, lock, ::presented, { redraw(it, first = false) }, { drawn(h, it) }).also {
                v.renderer = it
                it.resize(t, width, height)
                t.apply()
            }
        }
        // The first frame copies every surface whole: not on the main thread.
        redraw(r, first = true)
    }

    /** [h]'s surface is going away. */
    override fun detach(h: WindowHost) = guard("window ${h.windowId.u}: detach") {
        synchronized(lock) {
            val v = views[h.windowId]?.takeIf { it.host === h } ?: return@guard
            v.renderer?.destroy()
            v.renderer = null
        }
    }

    override fun windowState(h: WindowHost, s: WindowState) {
        val v = views[s.id]?.takeIf { it.host === h } ?: return
        if (v.sent == s) return
        v.sent = s
        link.send(Gui.window(s))
    }

    override fun send(frame: ByteArray) = link.send(frame)

    /** The next `ime` serial on this connection. */
    override fun nextImeSerial(): Int = imeSerial.incrementAndGet()

    /** The focused text input as last announced. */
    override val currentTextInput: TextInputState get() = textInput

    /** A key event came from input device [deviceId]: the guest's keymap follows the keyboard last typed on. */
    override fun typedOn(deviceId: Int) = keyboardLayouts.typedOn(deviceId)

    /** How touches reach window [id]: its app's input mode, Pointer where Touch can't reach the client. */
    override fun inputMode(id: Int): InputMode {
        val m = appSettings.of(appKey(id)).input
        return if (m == InputMode.TOUCH && !hasTouch(id)) InputMode.POINTER else m
    }

    /**
     * Window [id]'s scale for a [width] × [height] area at the display's
     * [density]: its app's size preset, lowered by the fit while the
     * client's minimum doesn't fit.
     */
    override fun fitScale(id: Int, width: Int, height: Int, density: Float): Float {
        val t = synchronized(lock) { state.windows[id]?.toplevel }
        val factor = appSettings.of(appKey(t)).size.factor
        // A compositor that sends no scale leaves the minimum's scale a guess that can be stale: no fit.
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

    /** Window [id]'s geometry in window pixels, larger than its view when the client's minimum is. */
    override fun contentSize(id: Int): Pair<Int, Int> = inputRead { state.windows[id]?.toplevel }?.let { it.width to it.height } ?: (0 to 0)

    /** The id window [id]'s settings go by: its app-list entry's, else its app id; "" for neither. */
    override fun appKey(id: Int): String = appKey(inputRead { state.windows[id]?.toplevel })

    private fun appKey(t: GuiMessage.Toplevel?): String = t?.app?.ifEmpty { t.appId }.orEmpty()

    override fun fullscreen(id: Int): Boolean = views[id]?.fullscreen == true

    /** The user took window [id] in or out of full screen; main thread only. */
    internal fun fullscreenChanged(id: Int, on: Boolean) {
        views[id]?.fullscreen = on
    }

    override fun setFullscreen(id: Int, on: Boolean) = guard("window ${id.u}: full screen") {
        val v = views[id] ?: return@guard
        v.fullscreen = on
        v.host?.fullscreen(on)
    }

    override fun typing(id: Int): Boolean = textInput.isIn(id)

    /** Whether window [id]'s client has a wl_touch, so Touch mode can reach it. */
    override fun hasTouch(id: Int): Boolean = inputRead { state.windows[id]?.toplevel?.touch } == true

    /** [block] under the session's lock; on the main thread, which input waits on, the wait is recorded as `mainLockWait`. */
    private inline fun <T> inputRead(block: () -> T): T {
        if (!Looper.getMainLooper().isCurrentThread) return synchronized(lock, block)
        val asked = System.nanoTime()
        return synchronized(lock) {
            GuiStats.record("mainLockWait", System.nanoTime() - asked)
            block()
        }
    }

    /** What shows window [id], for its menu's zoom items; null while nothing does. */
    override fun surfaceOf(id: Int): WindowSurface? = views[id]?.host?.surface

    /** Asks window [id]'s client to close, as its close button would; the client may ask first, or refuse. */
    override fun requestClose(id: Int) = link.send(Gui.close(id))

    /**
     * Moves window [id] into the terminal tab with agent id [tab], or ""
     * to a task of its own. The window moves when the compositor's
     * `toplevel` says so, as after a replay. With [shell] on, any [tab] means
     * the strip, and the compositor has no part in it.
     */
    override fun move(id: Int, tab: String) {
        if (shell) return if (tab.isEmpty()) popOut(id) else popIn(id)
        moving += id
        link.send(Gui.move(id, tab))
    }

    /** Takes window [id] out of the shell's strip, to a task of its own; nothing with [shell] off or for one that's out. */
    fun popOut(id: Int) = guard("window ${id.u}: pop out") {
        synchronized(lock) {
            if (!shell || id !in state.windows || !popped.add(id)) return@guard
            publish()
        }
        outOfTab(id)
    }

    /** Takes window [id] back into the shell's strip and shows it there; nothing for one that isn't out. */
    fun popIn(id: Int) = guard("window ${id.u}: pop in") {
        synchronized(lock) {
            if (!popped.remove(id)) return@guard
            publish()
        }
        undocked(id)
        intoTab(id, new = false, moved = true)
    }

    /** A view showing tab window [id], for the terminal screen while that tab is selected; [release] it after. */
    override fun tabView(context: Context, id: Int): android.view.View = TabWindowView(context, this, id).let { t -> t.view.also { it.tag = t } }

    override fun pageView(context: Context, page: PageHost, window: WindowTab): PageWindow = TabWindowView(context, this, window.id, page, window.instance).also { it.view.tag = it }

    override fun release(view: android.view.View) {
        (view.tag as? TabWindowView)?.release()
    }

    // --- A window on a monitor ---

    /**
     * Shows window [id] on the first monitor, and returns the one there to
     * the phone. A window in a tab leaves it first, and takes the monitor as
     * its activity binds.
     */
    override fun showOnMonitor(id: Int) = dock.showOnMonitor(id)

    /** The monitor window [id] belongs on, for an activity that binds it; null for the phone. */
    internal fun monitorOf(id: Int): Monitor? = dock.monitorOf(id)

    /** Window [id] isn't on a monitor any more; nothing when it wasn't. */
    internal fun undocked(id: Int) = dock.undocked(id)

    /** [h] shows its window in another surface from here on; until that one speaks for it, the client hears it's hidden unless [shown]. */
    internal fun rehost(h: WindowHost, shown: Boolean) {
        detach(h)
        if (!shown) views[h.windowId]?.takeIf { it.host === h }?.let(::hide)
    }

    private fun hide(v: View) {
        v.sent = v.sent?.copy(focused = false, visible = false)?.also { link.send(Gui.window(it)) }
    }

    private fun activity(id: Int): GuiWindowActivity? = views[id]?.host as? GuiWindowActivity

    // --- Launches, from a splash on the main thread ---

    /** [a] shows launch [id]'s splash and binds the window it opens. */
    internal fun own(id: String, a: GuiWindowActivity) {
        owners[id] = a
    }

    /** [a] no longer waits on launch [id]; a window it claimed but never bound opens on its own. */
    internal fun disown(id: String, a: GuiWindowActivity) = guard("launch $id: disown") {
        if (!owners.remove(id, a)) return@guard
        val opened = launches[id]?.state?.value as? LaunchState.Opened ?: return@guard
        val v = views[opened.window] ?: return@guard
        if (v.claimed && v.host == null) {
            v.claimed = false
            openWindow(opened.window)
        }
    }

    /**
     * Binds [a], a launch's splash, to [window]: the window the launch
     * opened, or the one it activated when that has no activity yet. False
     * when the window is gone or another activity shows it.
     */
    internal fun bindLaunched(a: GuiWindowActivity, window: Int): Boolean = guard("window ${window.u}: bind a launch", false) {
        val instance = synchronized(lock) {
            val v = views[window] ?: return@guard false
            if (v.host != null && v.host !== a) return@guard false
            state.instance
        } ?: return@guard false
        bind(a, a.taskId, instance, window).also { if (it) views[window]?.claimed = false }
    }

    /**
     * Brings [window]'s task or tab forward, opening it when it has none;
     * only while Android lets pocketnix. [byGuest]: its client asked, not the
     * user.
     */
    internal fun raise(window: Int, byGuest: Boolean = false) {
        if (!tasks.visible) return
        val v = views[window] ?: return
        if (inApp(window)) {
            v.claimed = false
            showTab(window, if (shell && byGuest) guestSelectTab else selectTab)
            return
        }
        if (v.host != null && tasks.toFront(v.taskId)) return
        if (!v.claimed) openWindow(window)
    }

    /**
     * With [shell] on, waits until [window], which a launch ended with, can be
     * brought forward: pocketnix is in sight ([visible]) and a replay that
     * brings the window is over, as until then the strip can't go to it. Also
     * returns once the window is gone.
     */
    internal suspend fun awaitRaisable(window: Int, visible: Flow<Boolean>) {
        if (!shell) return
        combine(visible, tabWindows, windows) { inSight, _, _ ->
            synchronized(lock) { window !in state.windows || (inSight && views[window]?.replaying != true) }
        }.first { it }
    }

    /**
     * A launch's splash ended with [window], which it can't show itself:
     * brings it forward. In the shell, a user who is no longer [watching] the
     * splash isn't taken along: a window it [opened] has the strip's rules for
     * a [launched] one, and one it activated is raised as the guest's wish.
     */
    internal fun raiseLaunched(window: Int, opened: Boolean, watching: Boolean) {
        if (!shell || watching) return raise(window)
        if (!opened) raise(window, byGuest = true)
    }

    /**
     * Opens app-list entry [entry]: brings its newest window forward, unless
     * there's none or the user asked for a [newWindow] or an [action]; else
     * starts the guest if it's off and launches it. While a replay may still
     * bring its window, the shell decides that at the replay's end. Without
     * [tell], [launched] doesn't hear of it. Main thread only.
     */
    fun openApp(entry: String, action: String = "", newWindow: Boolean = false, tell: Boolean = true): AppOpening {
        val any = !newWindow && action.isEmpty()
        val open = if (any) synchronized(lock) { state.windows.values.lastOrNull { it.toplevel.app == entry && !(shell && views[it.id]?.replaying == true) }?.id } else null
        if (open != null) {
            raise(open)
            return AppOpening.Raised(open)
        }
        val missing = app.guestLifecycle.startIfReady()
        return if (missing.isEmpty()) AppOpening.Launched(launch(entry, action, tell, reuse = shell && any)) else AppOpening.Missing(missing)
    }

    /** Under [lock]. */
    private fun newestWindow(app: String): Int? = state.windows.values.lastOrNull { it.toplevel.app == app }?.id

    /** Starts entry [app]; it becomes a recent app. */
    internal fun launch(app: String, action: String, tell: Boolean = true, reuse: Boolean = false): Launch {
        catalog.launched(app)
        shortcuts.update()
        // Under the lock, as the replay can end since [openApp] looked for a window.
        val launch = synchronized(lock) { launches.start(app, action, reuse = reuse, open = if (reuse) newestWindow(app) else null) }
        if (tell) launched(launch.id)
        return launch
    }

    /** The app-list entry toplevel [window] belongs to, if the list has it. */
    internal fun appOf(window: Int): AppEntry? = synchronized(lock) { state.windows[window]?.toplevel?.app }?.let(catalog::app)

    /** The titles of the open windows, for asking before the VM stops. */
    override fun windowTitles(): List<String> = synchronized(lock) { state.windows.keys.toList() }.map(::title)

    /** An icon's size in pixels: a launcher grid's, or [large] for a splash or shortcut. */
    override fun iconSize(large: Boolean): Int {
        val dp = if (large) LARGE_ICON_DP else SMALL_ICON_DP
        return (dp * app.resources.displayMetrics.density).roundToInt().coerceIn(GuiWire.MIN_ICON_SIZE, GuiWire.MAX_ICON_SIZE)
    }

    /** Asks for every icon the list names that isn't cached, once per connection. */
    private fun requestIcons() {
        val wanted = catalog.missingIcons(listOf(iconSize(false), iconSize(true)).distinct())
        val ask = synchronized(lock) { wanted.filter { askedIcons.add(it) } }
        for ((key, size) in ask) link.send(Gui.icon(key, size))
    }

    internal fun title(id: Int): String = views[id]?.title?.ifEmpty { null } ?: app.getString(CoreR.string.app_name)

    private fun title(t: GuiMessage.Toplevel): String = t.title.ifEmpty { t.appId }

    /** For `pocketnix control stats`: [GuiStats], the display's frame interval and each window's surfaces. */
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
                    .put("scale", w.toplevel.scale).put("sent", views[w.id]?.sent?.toString()).put("surfaces", surfaces)
            )
        }
        GuiStats.json().put("frameNs", dock.frameNs).put("connected", link.connected).put("windows", windows)
    }

    /** Counts [commits] that carry pixels, one counter per encoding (`pagesCommits`: read from guest RAM; `videoCommits`: H.264). */
    private fun countEncodings(commits: List<Commit>) {
        var raw = 0L
        var zstd = 0L
        var pages = 0L
        var h264 = 0L
        for (c in commits) {
            if (!c.buffer) continue
            when (c.encoding) {
                GuiWire.ENCODING_VIDEO -> h264++
                GuiWire.ENCODING_PAGES -> pages++
                GuiWire.ENCODING_ZSTD -> zstd++
                else -> raw++
            }
        }
        if (raw > 0) GuiStats.add("rawCommits", raw)
        if (zstd > 0) GuiStats.add("zstdCommits", zstd)
        if (pages > 0) GuiStats.add("pagesCommits", pages)
        if (h264 > 0) GuiStats.add("videoCommits", h264)
    }

    /** Debug dumps: the connection, every window, the hash checks, the app list and the launches waited on. */
    override fun dump(): List<String> = synchronized(lock) {
        listOf(
            // The CLI's guiUp and dumpGUI read this line's start, after the dump's `gui `.
            "connected=${link.connected} ready=${_ready.value} instance=${state.instance} hashes ok=$hashesOk bad=$hashesBad",
            "apps=${catalog.apps.map { it.id }} recent=${catalog.recent.map { it.id }} launcher=${shortcuts.launcherEnabled} " +
                "launches=${owners.keys.map { "$it:${launches[it]?.state?.value}" }}"
        ) +
            state.windows.values.map { w ->
                val v = views[w.id]
                val surfaces = state.surfaces.values.filter { it.window == w.id }
                    .joinToString(" ") { "${it.id.u}:${it.role}:${it.content.width}x${it.content.height}" }
                "window ${w.id.u} '${title(w.id)}' app=${w.toplevel.app} launch=${w.toplevel.launch} tab=${w.toplevel.tab} " +
                    "host=${v?.host?.javaClass?.simpleName} shown=${v?.renderer != null} " +
                    "settings=${appSettings.of(appKey(w.toplevel))} min=${w.toplevel.minWidth}x${w.toplevel.minHeight}@${w.toplevel.scale} " +
                    "geometry=${w.toplevel.width}x${w.toplevel.height} zoom=${v?.host?.surface?.zoom?.let { "${it.scale}@${it.x},${it.y}" }} " +
                    "seq=${w.lastSeq.u} sent=${v?.sent} monitor=${monitorOf(w.id)?.displayId ?: "-"} surfaces=[$surfaces]"
            }
    }

    companion object {
        private const val TAG = "GuiSession"
        private const val RELAUNCH_MS = 2_000L
        private const val SMALL_ICON_DP = 48
        private const val LARGE_ICON_DP = 96

        /**
         * Removes every window task, and once the first activity is created
         * every launch task but its own: at process start, those belong to a
         * dead session.
         */
        fun sweep(context: Context) {
            guard("sweeping window tasks") { GuiWindowActivity.removeTasks(context) { true } }
            // A launch's task can't be told from a fresh one while the process starts, but by its first
            // activity every other launch task is a card from a dead session.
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
    get() = taskInfo.baseIntent.data?.let(GuiWindowActivity::parse)?.second ?: 0

internal fun windowUri(instance: String, id: Int): Uri = Uri.Builder().scheme(GuiWindowActivity.SCHEME).authority("window")
    .appendPath(instance).appendPath(id.u.toString()).build()
