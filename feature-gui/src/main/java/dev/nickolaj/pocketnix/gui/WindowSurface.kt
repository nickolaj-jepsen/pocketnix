package dev.nickolaj.pocketnix.gui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.graphics.Region
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceControl
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.widget.FrameLayout
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.RevealGesture
import kotlin.math.max

/**
 * The view a guest window shows in, for either host: its layers, its size
 * and scale (the size preset and the automatic fit), its zoom, the touches,
 * mouse events and keys that reach it, and its phone keyboard. Main thread
 * only.
 */
class WindowSurface internal constructor(
    context: Context,
    private val session: WindowSession,
    private val host: WindowHost,
    /** Whether [host] still shows the window: a dismissed host's surface tells the session nothing. */
    private val bound: () -> Boolean,
    /** Set when [root] goes on a monitor, with the phone as its trackpad and keyboard. */
    private val remote: Remote? = null,
    /** Whether the window may take the view focus, and show or hide the phone keyboard. */
    private val mayType: () -> Boolean = { true },
    /** The host's part of the `window` message, given whether the surface exists. */
    private val flags: (attached: Boolean) -> Flags
) {
    /** Where a window on [monitor] takes its touches and phone keyboard from, whatever the app's input mode. */
    internal class Remote(val pad: PadView, val monitor: Monitor) {
        val feel get() = TrackpadFeel.on(monitor, pad.resources.displayMetrics.density)
    }

    data class Flags(val focused: Boolean, val visible: Boolean, val maximized: Boolean, val fullscreen: Boolean = false)

    private val id = host.windowId
    private val main = Handler(Looper.getMainLooper())
    private val push = Runnable { pushState() }
    private val refit = Runnable { pushState() }
    private val fit = FitHold()

    // The state the guest last heard, whose size stands while a resize settles.
    private var told: WindowState? = null
    val view: SurfaceView = GuiView(context)
    private val cursorView = (remote?.let { TrackpadCursor(context, it.monitor.scale) } ?: TrackpadCursor(context)).apply { visibility = View.GONE }

    /** Whether the window shows on a monitor. */
    internal val onMonitor: Boolean get() = remote != null

    /** What a host puts on screen: the window's view, with Trackpad mode's cursor over it. */
    val root: FrameLayout = Root(context).apply {
        addView(view, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        addView(cursorView)
    }
    val zoom = Zoom()
    private val gestures = ZoomGestures(zoom, ::panned)

    // Whether the view follows the text cursor: until the user pans away, and again once they type or tap a field.
    private var following = true
    private var tapped = false
    private var textSession = 0

    /** The window's scale as last sent: pixels per logical pixel. */
    var scale = remote?.monitor?.scale ?: density
        private set
    internal val input = WindowInput(id, session::send, { scale }, zoom, session.modifiers)
    internal val ime = WindowIme(remote?.pad ?: view, id, session, input, zoom, anchored = remote == null, mayType)

    /** The view's size in pixels: the window's, before zoom. */
    var width = 0
        private set
    var height = 0
        private set
    var attached = false
        private set
    private var layers: Layers? = null

    /** Touch mode's zoom toggle: touches pan and pinch the view instead of reaching the app. */
    var zooming = false

    /** Pixels the phone keyboard (and the row above it) takes off the view's height: the fit measures the window without it. A monitor's window has no fit. */
    var keyboardHeight = 0
        set(v) {
            if (field == v) return
            field = v
            // It comes with a resize, which the push waits out.
            main.removeCallbacks(push)
            main.postDelayed(push, RESIZE_DEBOUNCE_MS)
        }

    /** The bar of a window with the whole screen: over it once it's asked for, until the person is back at the window. */
    interface HiddenBar {
        val shown: Boolean

        fun show()

        fun hide()
    }

    /**
     * While set, a finger's swipe up from the view's bottom edge shows it.
     * The app gets the touch until then, as any other, and the input mode
     * then cancels it. A touch on the window hides it.
     */
    var hiddenBar: HiddenBar? = null
    private var reveal = RevealGesture(1f)

    // The gesture is the swipe, and the rest of it nobody's.
    private var revealed = false

    private val density: Float get() = view.resources.displayMetrics.densityDpi / 160f

    // The touch modes, and the one the current gesture started in.
    private val timer = object : Timer {
        override fun schedule(delayMs: Long, r: Runnable) {
            val guarded = Runnable { guard("window ${id.u}: touch timer") { r.run() } }
            timers[r] = guarded
            main.postDelayed(guarded, delayMs)
        }

        override fun cancel(r: Runnable) {
            timers.remove(r)?.let(main::removeCallbacks)
        }
    }
    private val timers = HashMap<Runnable, Runnable>()
    private val slop = ViewConfiguration.get(remote?.pad?.context ?: context).let {
        TouchSlop(it.scaledTouchSlop.toFloat(), ViewConfiguration.getLongPressTimeout().toLong(), TAP_MS)
    }
    private val touchPoints = TouchPoints(id, session::send, zoom)
    private val pointer = PointerGestures(id, session::send, zoom, ::panned, timer, slop)
    private val trackpad = TrackpadGestures(id, session::send, zoom, ::panned, timer, slop, ::windowBounds, remote?.feel ?: TrackpadFeel()) { placeCursor() }

    // On a monitor, a mouse moved there last: Android draws that one's cursor itself.
    private var mouse = false
    private var gesture: ((MotionEvent) -> Boolean)? = null

    private val callback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) {}

        override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) = guard("window ${id.u}: surface") {
            val resized = w != width || h != height
            width = w
            height = h
            attached = true
            val sc = view.surfaceControl
            if (layers?.parent !== sc) {
                layers?.release()
                layers = Layers(sc)
            }
            relayout()
            settingsChanged()
            // Docked moves and resizes come as two sizes in a row (the caption inset lands second), and
            // the keyboard resizes a page in steps.
            if (resized) {
                main.removeCallbacks(push)
                main.postDelayed(push, RESIZE_DEBOUNCE_MS)
            } else {
                pushState()
            }
        }

        override fun surfaceDestroyed(holder: SurfaceHolder) = guard("window ${id.u}: surface gone") {
            attached = false
            if (bound()) session.detach(host)
            layers?.release()
            layers = null
            main.removeCallbacks(push)
            pushState()
        }
    }

    init {
        attachInputListeners()
        ime.onTyped = { following = true }
        main.post { guard("window ${id.u}: text input") { if (bound()) textInput(session.currentTextInput) } }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachInputListeners() {
        view.apply {
            holder.addCallback(callback)
            isFocusable = true
            isFocusableInTouchMode = true
            // A hardware key leaves touch mode, and the focus highlight would tint the whole window.
            defaultFocusHighlightEnabled = false
            setOnTouchListener { v, e ->
                // The listener consumes the touch, so the view never takes focus itself.
                if (!v.isFocused && mayType()) v.requestFocus()
                if (e.actionMasked == MotionEvent.ACTION_DOWN) ime.touched()
                guard("window ${id.u}: touch", false) { bound() && touch(e) }
            }
            setOnGenericMotionListener { _, e -> guard("window ${id.u}: motion", false) { bound() && motion(e) } }
        }
        remote?.pad?.let { pad ->
            pad.connect = { out -> guard("window ${id.u}: input connection", null) { ime.connect(out) } }
            pad.setOnTouchListener { v, e ->
                if (!v.isFocused) v.requestFocus()
                if (e.actionMasked == MotionEvent.ACTION_DOWN) ime.touched()
                guard("window ${id.u}: trackpad", false) { bound() && padTouch(e) }
            }
        }
    }

    private fun touch(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) tapped = true
        if (reveals(e)) return true
        // A mouse or touchpad reaches the app in every mode.
        if (!finger(e)) return motion(e)
        // A gesture keeps the mode it started in.
        if (e.actionMasked == MotionEvent.ACTION_DOWN || gesture == null) gesture = pick()
        val g = gesture ?: return false
        val r = g(e)
        if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) gesture = null
        return r
    }

    private fun finger(e: MotionEvent) = e.isFromSource(InputDevice.SOURCE_TOUCHSCREEN) && e.getToolType(0) != MotionEvent.TOOL_TYPE_MOUSE

    /** A mouse or touchpad event on the window's view. */
    private fun motion(e: MotionEvent): Boolean {
        if (remote != null) mouse(true)
        return input.motion(e)
    }

    /** A touch on the phone, for a window on a monitor. A mouse's place on the phone means nothing there. */
    private fun padTouch(e: MotionEvent): Boolean {
        if (!finger(e)) return false
        mouse(false)
        trackpad.on(Touches.of(e))
        return true
    }

    private fun mouse(on: Boolean) {
        if (mouse == on) return
        mouse = on
        settingsChanged()
    }

    private fun pick(): (MotionEvent) -> Boolean {
        val m: TouchMode = when (session.inputMode(id)) {
            InputMode.TOUCH -> if (zooming) gestures else touchPoints
            InputMode.POINTER -> pointer
            InputMode.TRACKPAD -> trackpad
        }
        return { e -> m.on(Touches.of(e)).let { true } }
    }

    /** The user's fingers moved the zoom. */
    private fun panned() {
        following = false
        tapped = false
        place()
    }

    fun resetZoom() {
        if (zoom.reset()) place()
    }

    /** Watches for the swipe that shows [hiddenBar]; true once one took the gesture from the app. */
    private fun reveals(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                revealed = false
                reveal.stop()
                val bar = hiddenBar ?: return false
                if (bar.shown) return false.also { bar.hide() }
                reveal = RevealGesture(view.resources.displayMetrics.density)
                val gestures = view.rootWindowInsets?.getInsets(WindowInsets.Type.mandatorySystemGestures())?.bottom ?: 0
                reveal.down(e.x, e.y, height.toFloat(), gestures, finger(e))
            }

            MotionEvent.ACTION_POINTER_DOWN -> reveal.stop()

            MotionEvent.ACTION_MOVE -> if (reveal.move(e.x, e.y)) {
                revealed = true
                // The app has had the touch so far: it ends without effect, as when a system gesture takes it.
                gesture?.let { g ->
                    val cancel = MotionEvent.obtain(e).apply { action = MotionEvent.ACTION_CANCEL }
                    try {
                        g(cancel)
                    } finally {
                        cancel.recycle()
                    }
                }
                gesture = null
                hiddenBar?.show()
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                reveal.stop()
                return revealed.also { revealed = false }
            }
        }
        return revealed
    }

    /** A key event for the window; true when it went to the guest. */
    fun key(e: KeyEvent): Boolean = ime.key(e)

    /** The focused text input changed, whichever window it's in. */
    internal fun textInput(s: TextInputState) {
        ime.textInput(s)
        if (!s.active || s.window != id) return
        if (s.session != textSession) {
            textSession = s.session
            // Without a touch it's the same field again, as Android's window focus came back.
            if (tapped) following = true
            tapped = false
        }
        if (following) s.cursorRect?.let(::reveal)
    }

    /** Pans a clipped or zoomed window on the phone so the text cursor at [r] (window pixels) shows. */
    private fun reveal(r: PixelRect) {
        if (remote != null || width <= 0 || height <= 0) return
        val margin = REVEAL_MARGIN_DP * view.resources.displayMetrics.density
        val left = zoom.x + r.x * zoom.scale
        val top = zoom.y + r.y * zoom.scale
        val right = zoom.x + (r.x + r.width) * zoom.scale
        val bottom = zoom.y + (r.y + r.height) * zoom.scale
        val dx = when {
            left < 0 -> -left + margin
            right > width -> width - right - margin
            else -> 0f
        }
        val dy = when {
            top < 0 -> -top + margin
            bottom > height -> height - bottom - margin
            else -> 0f
        }
        if ((dx != 0f || dy != 0f) && zoom.panBy(dx, dy)) place()
    }

    /** The toplevel or its settings changed: its size, minimum or preset. */
    fun refresh() {
        settingsChanged()
        relayout()
        pushState()
    }

    private val trackpadMode: Boolean get() = remote != null || session.inputMode(id) == InputMode.TRACKPAD

    /** The input mode may have changed: Trackpad mode's cursor, which a monitor's window always has, shows or goes. */
    private fun settingsChanged() {
        if (trackpadMode && width > 0) trackpad.place()
        cursorView.visibility = if (trackpadMode && !mouse && session.drawsCursor) View.VISIBLE else View.GONE
        placeCursor()
    }

    /** The client's cursor name, for the cursor Trackpad mode draws. */
    fun cursor(name: String) {
        cursorView.shape = name
    }

    /**
     * Sends the window's state, with the scale its preset and the fit give it.
     * While a resize settles, or with no surface, its size and scale stay as
     * last sent: the view's height and [keyboardHeight] change apart, and a
     * client that answers each step of a resize is laid out for each.
     */
    fun pushState() {
        // Before the view has a size, 0 × 0 would let the client pick one, which can be past what the
        // compositor accepts (GTK's natural size at the output's integer scale): wait for the first.
        if (!bound() || width <= 0 || height <= 0) return
        val f = flags(attached)
        val last = told?.takeIf { !attached || main.hasCallbacks(push) }
        val state = if (last != null) {
            last.copy(focused = f.focused, visible = f.visible, maximized = f.maximized, fullscreen = f.fullscreen)
        } else {
            scale = remote?.monitor?.scale ?: fitted()
            WindowState(id, width, height, scale, f.focused, f.visible, f.maximized, f.fullscreen)
        }
        told = state
        session.windowState(host, state)
    }

    private fun fitted(): Float {
        val now = SystemClock.uptimeMillis()
        val whole = height + keyboardHeight
        val s = fit.scale(FitHold.Basis(width, whole, session.presetScale(id, density)), session.fitScale(id, width, whole, density), now)
        main.removeCallbacks(refit)
        fit.wait(now)?.let { main.postDelayed(refit, it) }
        return s
    }

    /** Fits the zoom to the view and the content, which may be larger when the client's minimum is. */
    private fun relayout() {
        val l = layers ?: return
        val (cw, ch) = session.contentSize(id)
        zoom.layout(width, height, cw, ch)
        if (trackpadMode) trackpad.clamp()
        place()
        if (bound()) session.attach(host, l.zoom, max(width, cw), max(height, ch))
    }

    private fun place() {
        placeCursor()
        val l = layers ?: return
        SurfaceControl.Transaction().also { l.place(it, width, height, zoom) }.apply()
    }

    private fun placeCursor() {
        if (cursorView.visibility != View.VISIBLE || trackpad.x.isNaN()) return
        cursorView.moveTo(zoom.x + trackpad.x * zoom.scale, zoom.y + trackpad.y * zoom.scale)
    }

    /**
     * The window's size in window pixels: the view's, or the client's
     * geometry where that's larger. On a monitor the view's alone: there's no
     * panning to the rest, and until the client hears of the monitor its
     * geometry is the phone's, which would put the cursor out of sight.
     */
    private fun windowBounds(): Pair<Int, Int> {
        if (remote != null) return width to height
        val (cw, ch) = session.contentSize(id)
        return max(width, cw) to max(height, ch)
    }

    /** The host stops showing the window. */
    fun release() {
        main.removeCallbacks(push)
        main.removeCallbacks(refit)
        // The pad goes mid-touch when the monitor is unplugged: a drag's button mustn't stay down.
        if (remote != null) trackpad.on(Touches.CANCEL)
        for (r in timers.values) main.removeCallbacks(r)
        timers.clear()
        input.release()
        ime.release()
    }

    /** The window's view: a text editor to Android, whose keyboard input goes through [ime], unless the pad of [remote] is. */
    private inner class GuiView(context: Context) : SurfaceView(context) {
        override fun onCheckIsTextEditor(): Boolean = remote == null

        override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? = if (remote != null) null else guard("window ${id.u}: input connection", null) { ime.connect(outAttrs) }
    }

    /**
     * Counts as opaque to Android, which otherwise leaves what's over the
     * surface out of the picture, but for where the last layout had the
     * cursor: moving it is no layout. Compose's AndroidView does this for
     * the views in it, and a monitor's window isn't in one.
     */
    private class Root(context: Context) : FrameLayout(context) {
        override fun gatherTransparentRegion(region: Region?): Boolean {
            val at = IntArray(2).also(::getLocationInWindow)
            region?.op(at[0], at[1], at[0] + width, at[1] + height, Region.Op.DIFFERENCE)
            return true
        }
    }

    /**
     * Two layers between the view's surface and the window's own: one clips
     * to the view, the other carries the zoom, so a zoom never waits on the
     * session's lock.
     */
    private class Layers(val parent: SurfaceControl) {
        private val clip = SurfaceControl.Builder().setName("gui-clip").setParent(parent).build()
        val zoom: SurfaceControl = SurfaceControl.Builder().setName("gui-zoom").setParent(clip).build()

        fun place(t: SurfaceControl.Transaction, width: Int, height: Int, z: Zoom) {
            t.setCrop(clip, Rect(0, 0, width, height))
            t.setScale(zoom, z.scale, z.scale)
            t.setPosition(zoom, z.x, z.y)
            t.setVisibility(clip, true)
            t.setVisibility(zoom, true)
        }

        fun release() {
            SurfaceControl.Transaction().reparent(clip, null).apply()
            zoom.release()
            clip.release()
        }
    }

    private companion object {
        const val RESIZE_DEBOUNCE_MS = 150L

        // The longest two-finger tap that still right-clicks.
        const val TAP_MS = 300L

        // Room kept around a text cursor panned into view.
        const val REVEAL_MARGIN_DP = 16
    }
}
