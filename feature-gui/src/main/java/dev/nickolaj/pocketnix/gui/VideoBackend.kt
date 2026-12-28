package dev.nickolaj.pocketnix.gui

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.PointerIcon
import android.view.SurfaceControl
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.VisibleForTesting
import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.agent.AgentException
import dev.nickolaj.pocketnix.agent.GuiConfig
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.WindowKind
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.PageFlags
import dev.nickolaj.pocketnix.coreui.PageHost
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

/** Where a stream's picture goes: decoding it, showing it and answering for it ([VideoFlow]). Safe from any thread. */
internal interface VideoOutput {
    /** A stream was answered; its first unit is a keyframe of [width] × [height]. */
    fun streamStarted(width: Int, height: Int)

    fun unit(unit: VideoMessage.AccessUnit)

    /** Units from the next, a keyframe, are [width] × [height]. */
    fun sizeChanged(width: Int, height: Int)

    /** The stream ended; the last picture stays up. */
    fun streamEnded()

    /** Show the picture under [parent], scaled to [width] × [height]; main thread. [drawn] hears of a new [parent]'s first picture, on any thread. */
    fun attach(parent: SurfaceControl, width: Int, height: Int, drawn: () -> Unit)

    /** Whether anyone can see the view, from its [attach] on, which starts as seen: unseen, answer nothing; main thread. */
    fun visible(on: Boolean)

    /** The view went: answer nothing until the next [attach]; main thread. */
    fun detach()

    /** For the dump: what's decoding. */
    fun describe(): String
}

/**
 * The guest's whole desktop as one window, on a `video` stream
 * (docs/video-protocol.md). The stream opens when the user opens the desktop,
 * as that starts it, once a view has given it a size. Leaving its page or a
 * dropped link keeps it running and redials; only [requestClose], the bridge's
 * `ended` or a refusal stop the redials, until [open] or [tryAgain].
 */
class VideoBackend internal constructor(
    private val app: Context,
    private val appVersion: String,
    /** The active guest, whose desktop this is. */
    private val guest: () -> GuestRecord,
    overrides: OverrideStore,
    /** `failed` hears why no picture can be decoded, and null once one was after all. */
    makeOutput: (send: (ByteArray) -> Unit, failed: (String?) -> Unit) -> VideoOutput
) : GuiBackend,
    WindowSession {
    constructor(app: Context, appVersion: String, guest: () -> GuestRecord, overrides: OverrideStore = PrefsOverrideStore(app, guest)) :
        this(app, appVersion, guest, overrides, ::VideoPipeline)

    override val launcher: GuiLauncher? get() = null
    override val canMoveOut: Boolean get() = false
    override val closeEndsDesktop: Boolean get() = dialed
    override val drawsCursor: Boolean get() = false
    override val modifiers = GuestModifiers()
    override val appSettings = AppSettings(overrides)

    @Volatile override var requestFocus: (WindowKey, Boolean) -> Unit = { _, _ -> }

    private val _stripWindows = MutableStateFlow<List<GuiWindow>>(emptyList())
    override val stripWindows: StateFlow<List<GuiWindow>> = _stripWindows.asStateFlow()
    private val _ready = MutableStateFlow(false)
    override val ready: StateFlow<Boolean> = _ready.asStateFlow()

    private val main = Handler(Looper.getMainLooper())
    private val link = VideoLink(
        object : VideoLink.Listener {
            override fun connected(answer: VideoAnswer) = this@VideoBackend.connected(answer)
            override fun message(msg: VideoMessage) = this@VideoBackend.message(msg)
            override fun disconnected(error: Throwable?) = this@VideoBackend.disconnected(error)
            override fun refused(reason: AgentException) = this@VideoBackend.refused(reason)
            override fun closed() = this@VideoBackend.closed()
        }
    )
    private val output = makeOutput(link::send, ::undecoded)
    private val keyboardLayouts = KeyboardLayouts(app) { l -> link.send(Gui.keyboardLayout(l.layout, l.variant)) }
    private val imeSerial = AtomicInteger()

    @Volatile private var textInput = TextInputState.NONE

    /** The agent's dialer while the guest's up. */
    @Volatile private var dialer: AgentDialer? = null

    /** The user opened the desktop, and since then neither they nor the guest ended it, nor was it refused. */
    @Volatile private var opened = false

    /** A stream was dialed for this desktop, and not refused before one [reached] it: it may be running in the guest. */
    @Volatile private var dialed = false

    /** A stream of this desktop was answered, so it ran: no later refusal says that it ended. */
    @Volatile private var reached = false

    /** The last answer's or `output`'s size and scale in force. */
    @Volatile private var stream: VideoMessage.Output? = null

    /** The last answer. */
    @Volatile private var answer: VideoAnswer? = null

    /** `output`s not answered yet, during which positions are dropped. */
    private val settling = AtomicInteger()

    /** The view's size in pixels, what input positions come in. */
    @Volatile private var view = 0 to 0
    private var placed = false

    /** What the view wants, from its last `window` state; null before it has one. */
    @Volatile private var wanted: StreamAsk? = null

    /** What the bridge was last asked for on this connection. */
    @Volatile private var asked: StreamAsk? = null

    /** A close the guest's link was down for. */
    @Volatile private var closePending = false

    /** A `close` is on its way, and its stream hasn't ended. */
    @Volatile private var closing = false

    /** What the page says: what refused the stream, or that it's on its way; null over a picture. */
    @Volatile private var message: String? = null

    /** The user has it full screen. */
    @Volatile private var fullscreen = false

    /** The host showing the desktop; main thread. */
    private var host: WindowHost? = null

    /** Binds a host without a view, for a JVM test: the rest of this class takes any. */
    @VisibleForTesting
    internal fun bindForTest(h: WindowHost) {
        host = h
    }

    private val closeTimeout = Runnable {
        guard("desktop: close timed out") {
            if (closing) {
                Log.w(TAG, "the bridge didn't end the stream after close")
                link.stop()
                closed()
            }
        }
    }

    init {
        appSettings.onChange = { onMain("desktop: settings") { host?.surface?.refresh() } }
    }

    override fun config(c: GuiConfig?) = appSettings.config(c)

    override fun start(dialer: AgentDialer, hashes: Boolean) {
        this.dialer = dialer
        if (closePending) {
            closePending = false
            sendClose()
        } else {
            dial()
        }
    }

    override fun open() {
        opened = true
        if (!link.connected) status(CONNECTING)
        val desktop = GuiWindow(Video.WINDOW, "", TITLE, host = guest().id, kind = WindowKind.DESKTOP)
        _stripWindows.value = listOf(desktop)
        requestFocus(desktop.key, false)
        dial()
    }

    /** The page's button after a refusal, or a picture that couldn't be decoded: a new stream comes with a new decoder. */
    internal fun tryAgain() {
        link.stop()
        opened = true
        status(CONNECTING)
        dial()
    }

    /** Opens the stream if the desktop is open and nothing is in the way; the Hello needs the view's size. */
    private fun dial() {
        val d = dialer ?: return
        if (!opened || closing || link.running || wanted == null) return
        dialed = true
        link.start(d, ::hello)
    }

    private fun hello(): JSONObject {
        val ask = wanted ?: displayAsk()
        asked = ask
        return Video.hello(appVersion, ask.width, ask.height, ask.scale)
    }

    /** With no view to go by, for a `close` alone. */
    private fun displayAsk(): StreamAsk = app.resources.displayMetrics.let { StreamAsk.of(it.widthPixels.coerceAtLeast(2), it.heightPixels.coerceAtLeast(2), it.density.coerceAtLeast(1f)) }

    override fun stop(closeWindows: Boolean) {
        dialer = null
        link.stop()
        closing = false
        main.removeCallbacks(closeTimeout)
        _ready.value = false
        if (closeWindows) {
            forgetDesktop()
            closePending = false
        }
    }

    private fun forgetDesktop() {
        opened = false
        dialed = false
        reached = false
        message = null
        fullscreen = false
        _stripWindows.value = emptyList()
    }

    override fun guestChanged() {
        forgetDesktop()
        closePending = false
        appSettings.reload()
    }

    // --- The link's thread ---

    private fun connected(answer: VideoAnswer) {
        this.answer = answer
        reached = opened
        stream = VideoMessage.Output(answer.width, answer.height, answer.scale)
        settling.set(0)
        // After `stream`, without which [send] drops them.
        modifiers.unsure()
        imeSerial.set(0)
        output.streamStarted(answer.width, answer.height)
        _ready.value = true
        status(null)
        keyboardLayouts.current.let { link.send(Gui.keyboardLayout(it.layout, it.variant)) }
        // The view may have changed while this dialed.
        askOutput()
    }

    private fun message(msg: VideoMessage) {
        when (msg) {
            is VideoMessage.AccessUnit -> output.unit(msg)

            is VideoMessage.Output -> {
                stream = msg
                settling.updateAndGet { (it - 1).coerceAtLeast(0) }
                output.sizeChanged(msg.width, msg.height)
            }

            is VideoMessage.TextInput -> textInput(msg.state)

            VideoMessage.Ended -> {
                Log.i(TAG, "the desktop ended")
                link.stop()
                forgetDesktop()
            }
        }
    }

    private fun disconnected(error: Throwable?) {
        // A stopped link's end may come after the next link's answer.
        if (error == null && link.connected) return
        Log.i(TAG, "disconnected${error?.let { ": ${it.message}" } ?: ""}")
        _ready.value = false
        textInput(TextInputState.NONE)
        output.streamEnded()
        if (error != null && opened) status(CONNECTING)
    }

    private fun refused(reason: AgentException) {
        opened = false
        dialed = reached
        status(reason.message ?: "The desktop refused to start.")
    }

    private fun closed() {
        closing = false
        main.removeCallbacks(closeTimeout)
        // The user opened it again while it ended.
        dial()
    }

    private fun textInput(s: TextInputState) {
        if (s == textInput) return
        textInput = s
        onMain("desktop: text input") { host?.surface?.textInput(s) }
    }

    private fun undecoded(why: String?) {
        if (why != null) {
            status("$UNDECODED$why")
        } else if (message?.startsWith(UNDECODED) == true) {
            status(null)
        }
    }

    private fun status(text: String?) {
        message = text
        onMain("desktop: status") { (host as? VideoPageView)?.let(::tell) }
    }

    private fun tell(page: VideoPageView) = message.let { page.message(it, failed = it != null && it != CONNECTING) }

    private fun onMain(what: String, block: () -> Unit) {
        main.post { guard(what, block) }
    }

    // --- The page ---

    override fun pageView(context: Context, page: PageHost, window: GuiWindow): PageWindow {
        val t = VideoPageView(context, this, window.id, page)
        host?.dismiss()
        host = t
        placed = false
        tell(t)
        t.view.tag = t
        // Later: the page is still being made here, and the strip has yet to get it.
        onMain("desktop: full screen") { if (host === t) t.fullscreen(fullscreen) }
        return t
    }

    override fun release(view: View) {
        val t = view.tag as? VideoPageView ?: return
        t.release()
        if (host === t) {
            output.detach()
            host = null
        }
    }

    override fun surfaceOf(id: Int): WindowSurface? = host?.surface

    override fun typing(id: Int): Boolean = textInput.isIn(id)

    override fun fullscreen(id: Int): Boolean = fullscreen

    override fun setFullscreen(id: Int, on: Boolean) = guard("desktop: full screen") {
        fullscreen = on
        host?.fullscreen(on)
    }

    /**
     * Ends the desktop and its apps: a `close` on the stream that's up or one
     * opened to send it, unless no stream got as far as starting one. No redial
     * after, until [open].
     */
    override fun requestClose(id: Int) {
        val running = dialed
        forgetDesktop()
        if (running) sendClose()
    }

    private fun sendClose() {
        val d = dialer
        if (d == null) {
            closePending = true
            return
        }
        closing = true
        if (!link.running) link.start(d, ::hello)
        link.close()
        main.postDelayed(closeTimeout, CLOSE_TIMEOUT_MS)
    }

    override fun windowTitles(): List<String> = if (opened || dialed) listOf(TITLE) else emptyList()

    override fun appKey(id: Int): String = DESKTOP_APP

    override fun hasTouch(id: Int): Boolean = answer?.touch == true

    // --- The window's session ---

    override val currentTextInput: TextInputState get() = textInput

    override fun send(frame: ByteArray) {
        if (frame.size < INPUT_HEADER) return link.send(frame)
        val type = frame[0].toInt()
        if (type !in GuiWire.POINTER_MOTION..GuiWire.TOUCH_FRAME) return link.send(frame)
        val s = stream ?: return
        val (vw, vh) = view
        if (vw <= 0 || vh <= 0) return
        val adapted = VideoInput.adapt(frame, s.width.toFloat() / vw, s.height.toFloat() / vh, settling.get() > 0) ?: return
        if (link.connected) GuiStats.input(Video.WINDOW)
        link.send(adapted)
    }

    override fun inputMode(id: Int): InputMode = inputInEffect(id)

    override fun presetScale(id: Int, density: Float): Float = density * appSettings.of(DESKTOP_APP).size.factor

    override fun fitScale(id: Int, width: Int, height: Int, density: Float): Float = presetScale(id, density)

    // The picture is scaled to the view, whatever the stream's size.
    override fun contentSize(id: Int): Pair<Int, Int> = 0 to 0

    override fun attach(h: WindowHost, parent: SurfaceControl, width: Int, height: Int) = guard("desktop: attach") {
        if (h !== host) return@guard
        view = width to height
        placed = true
        output.attach(parent, width, height) { onMain("desktop: first picture") { if (h === host) h.drawn() } }
    }

    override fun detach(h: WindowHost) = guard("desktop: detach") {
        if (h === host) output.detach()
    }

    override fun windowState(h: WindowHost, s: WindowState) {
        if (h !== host) return
        output.visible(s.visible)
        if (!s.visible) return
        // A host's first state may be all that says the view's size: the surface may not have attached yet.
        // Later ones can be behind it, while a resize settles.
        if (!placed) view = s.width to s.height
        val ask = StreamAsk.of(s.width, s.height, s.scale)
        // A keyboard over a landscape view leaves a sliver: the desktop keeps its layout, squashed until the keyboard goes.
        if (wanted == null || minOf(s.width, s.height) / s.scale >= MIN_LOGICAL_SIDE) wanted = ask
        askOutput()
        dial()
    }

    /** Tells the bridge what the view wants, if that isn't what it last heard; from the main and link threads, once each change. */
    @Synchronized
    private fun askOutput() {
        val want = wanted ?: return
        if (!link.connected || want == asked) return
        asked = want
        settling.incrementAndGet()
        link.send(Video.output(want.width, want.height, want.scale))
    }

    override fun nextImeSerial(): Int = imeSerial.incrementAndGet()

    override fun typedOn(deviceId: Int) = keyboardLayouts.typedOn(deviceId)

    // --- Debug ---

    override fun stats(): JSONObject = GuiStats.json().put("connected", link.connected).put("backend", GuiBackends.VIDEO).put("stream", stream?.let { "${it.width}x${it.height}@${it.scale}" })

    override fun dump(): List<String> = listOf(
        // The CLI's guiUp and dumpGUI read this line's start, after the dump's `gui `.
        "connected=${link.connected} ready=${_ready.value} instance=${answer?.instance}",
        "backend=${GuiBackends.VIDEO} opened=$opened closing=$closing stream=$stream wanted=$wanted settling=${settling.get()} touch=${answer?.touch} " +
            "input=${appSettings.of(DESKTOP_APP).input.id} output=[${output.describe()}] message=$message"
    )

    private companion object {
        const val TAG = "VideoBackend"
        const val TITLE = "Desktop"

        /** The settings' key for the one window. */
        const val DESKTOP_APP = "desktop"
        const val UNDECODED = "The picture can't be decoded: "
        const val CONNECTING = "Connecting to the desktop…"
        const val CLOSE_TIMEOUT_MS = 5_000L
        const val MIN_LOGICAL_SIDE = 100

        // [type u8][length u32]
        const val INPUT_HEADER = 5
    }
}

/** The desktop on [page] of the strip. */
internal class VideoPageView(context: Context, session: VideoBackend, override val windowId: Int, page: PageHost) : PageWindow {
    override val view: FrameLayout = FrameLayout(context)
    private var bound = true
    private var released = false
    private val presence = ViewPresence("desktop", view, page) { bound }
    private val label = TextView(context).apply {
        setTextColor(android.graphics.Color.WHITE)
        gravity = android.view.Gravity.CENTER
    }
    private val tryAgain = Button(context, null, android.R.attr.borderlessButtonStyle).apply {
        text = TRY_AGAIN
        isAllCaps = false
        setTextColor(android.graphics.Color.WHITE)
        setOnClickListener { guard("desktop: try again") { session.tryAgain() } }
    }
    private val note = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = android.view.Gravity.CENTER
        visibility = View.GONE
        addView(label)
        addView(tryAgain, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    }

    override val surface: WindowSurface = WindowSurface(context, session, this, { bound }, mayType = { presence.focused }, flags = presence::windowFlags)

    init {
        // The picture has the cursor in it.
        surface.view.pointerIcon = PointerIcon.getSystemIcon(context, PointerIcon.TYPE_NULL)
        view.setBackgroundColor(android.graphics.Color.BLACK)
        presence.show(surface)
        view.addView(note, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    }

    override fun flags(f: PageFlags) = presence.flags(f)

    /** Says [message] over the picture, with a way on where it [failed]; null for nothing. */
    fun message(message: String?, failed: Boolean) {
        label.text = message
        tryAgain.visibility = if (failed) View.VISIBLE else View.GONE
        note.visibility = if (message == null) View.GONE else View.VISIBLE
    }

    /** Stopped showing. Can be called again. */
    fun release() = guard("desktop: release") {
        if (released) return@guard
        released = true
        surface.release()
        bound = false
    }

    // Another page took the desktop, or the strip dropped this one.
    override fun dismiss() {
        bound = false
    }

    override fun toplevelChanged() = surface.refresh()

    override fun settingsChanged() = surface.refresh()

    override fun cursor(name: String) {}

    // There's nothing to minimize to.
    override fun minimize() {}

    override fun fullscreen(on: Boolean) = presence.fullscreen(on)

    override fun drawn() = presence.drawn()

    private companion object {
        const val TRY_AGAIN = "Try again"
    }
}
