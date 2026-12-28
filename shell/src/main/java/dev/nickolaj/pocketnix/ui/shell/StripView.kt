package dev.nickolaj.pocketnix.ui.shell

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.Log
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.core.graphics.withSave
import dev.nickolaj.pocketnix.core.WindowEntry
import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.PageView
import dev.nickolaj.pocketnix.coreui.WindowIcons
import kotlin.math.roundToInt

/** The page the strip last came to rest on. */
data class Front(
    val at: Focus,
    /** Its live view, whose footer, keyboard and selection are the shell's to use; null for the launcher and while there is none. */
    val page: PageView?,
    /** It has the whole screen. */
    val fullscreen: Boolean
)

/** What the strip reports, on the main thread. A callback may call [StripView.show] before it returns. */
interface StripCallbacks {
    /** A finger took the strip: [StripEvent.Held]. */
    fun held()

    /** The strip a finger held came to rest: [StripEvent.Settled]. Comes once after [held], unless [StripView.show] ended the hold. */
    fun settled(at: Focus)

    /** The strip came to rest on [at] at full size: [StripEvent.Landed]. */
    fun landed(at: Focus)

    /** The person picked a page in the overview, which stays open until [StripView.overview] says otherwise. */
    fun go(to: Focus)

    /** The person swiped a page of the overview up to close it. */
    fun close(key: WindowKey)

    /** The person's drag opened or closed the overview. [StripView.overview] has it already, and the strip is about to go [to] a page. */
    fun overview(open: Boolean, to: Focus)

    /** The pages came nearer the overview, or went further from it. Can come in a layout. */
    fun zoom(zoom: StripZoom)

    /** The finger is [past] the point from which letting go does something else, or back before it. */
    fun threshold(past: Boolean)

    /** The window asks to have the whole screen, or to give it back: [StripEvent.Fullscreen]. */
    fun fullscreen(key: WindowKey, on: Boolean)

    fun front(front: Front)

    /** The strip landed on another page, which has the view focus by now if it takes it. An open keyboard [stays], or is to be hidden. */
    fun keyboard(stays: Boolean)

    /** Vertical workspace drag in the overview: [dy] px from touch down. */
    fun workspaceDrag(dy: Float) {}

    /** Vertical workspace drag ended at [dy] px and [vy] px/s. */
    fun workspaceRelease(dy: Float, vy: Float) {}

    /** Vertical workspace drag was cancelled. */
    fun workspaceCancel() {}
}

/** Where a new [strip] takes the view, null to leave it be. The view is at, or flies to, [heading]; [holding] is its own word on [Strip.held]. */
internal fun destination(strip: Strip, holding: Boolean, heading: Focus): Focus? = strip.focus.takeIf { !strip.held && (holding || it != heading) }

/**
 * The strip's pages side by side, and the gestures on them. It fills the shell: the pages stand in the [room] left to them.
 * A drag, a flight and the overview only move and scale the pages, and they're laid out once the strip is at rest. What's in
 * it is [show]'s word, and moving it changes nothing but by [callbacks]. Main thread only.
 */
@SuppressLint("ViewConstructor")
class StripView(
    activity: Context,
    launcher: View,
    private var colors: ShellColors,
    private val callbacks: StripCallbacks,
    icons: WindowIcons,
    private val density: Float = activity.resources.displayMetrics.density
) : ViewGroup(activity) {
    private data class Room(val page: Sides, val fullscreen: Sides)

    private val motion = StripMotion(density)
    private val captions = StripCaptions(activity, density, icons, ::invalidate)
    private val backdrop = Paint()

    private val pool = PagePool(
        context = activity,
        launcher = launcher,
        density = density,
        colors = colors,
        addView = ::addView,
        removeView = ::removeView,
        onLifted = ::place,
        onFullscreen = callbacks::fullscreen,
        onPick = callbacks::go,
        onClose = callbacks::close,
        onRemoved = { gone -> if (touchHandler.lifted === gone) touchHandler.lifted = null },
        onPlanned = ::tell,
        icons = icons
    )

    private val touchHandler = StripTouchHandler(
        density = density,
        postDelayed = ::postDelayed,
        removeCallbacks = ::removeCallbacks,
        superDispatch = { super.dispatchTouchEvent(it) },
        touched = ::touched,
        leftInset = { laid.page.left },
        width = { geometry.width.toInt() },
        closeAt = { geometry.height * motion.zoom * CLOSE_PART },
        swipes = { swipes },
        moving = { motion.moving },
        overview = { overview },
        verticalWorkspaces = { x, y -> verticalWorkspaces && !onCard(x, y) },
        arrive = ::arrive,
        onAction = ::act
    )

    private var strip: Strip? = null
    private var stops: List<Focus> = emptyList()

    /** The page it last came to rest on. */
    private var rested = 0

    // A finger's hold that hasn't been reported as settled.
    private var holding = false
    private var geometry = StripGeometry(0f, 0f, 0f, 0)

    // Wanted, and what the pages are laid out in.
    private var room = Room(Sides(), Sides())
    private var laid = room

    private var landedOn: PageHolder? = null
    private var toldFront: Front? = null
    private var toldZoom = StripZoom()

    // The finger that drags the strip is on the bar.
    private var byBar = false

    // The page in front had the focus when the finger took the strip.
    private var kept = false
    private var zoomedOut = false

    private var ticking = false
    private var released = false

    private val pages: List<PageHolder> get() = pool.pages

    /** The activity is started. While it isn't, the strip is at rest and no page is visible. */
    var started = false
        set(v) {
            if (field == v) return
            field = v
            if (!v) {
                touchHandler.forgetHeld()
                finish()
                motion.stopSliding()
                place()
            }
            pool.plan()
        }

    /** A swipe from the left or right edge moves the strip, but for a page with the whole screen or one that keeps its edges ([PageView.edgeSwipes]). */
    var edges = true

    /** There are hosts to go between: a vertical drag that begins beside the overview's cards does that. */
    var verticalWorkspaces = false

    /** Notified on every change to [workspaceOffsetPx] so overview chrome glides in sync with the cards. */
    var onWorkspaceOffset: ((Float) -> Unit)? = null

    /** Vertical translation applied to the overview strip while dragging or animating between host workspaces. */
    var workspaceOffsetPx = 0f
        set(v) {
            if (field == v) return
            field = v
            onWorkspaceOffset?.invoke(v)
            place()
        }

    private var workspaceAnim: ValueAnimator? = null

    /** Smoothly animates [workspaceOffsetPx] from [from] back to 0. */
    fun animateWorkspaceOffset(from: Float) {
        workspaceAnim?.cancel()
        if (!animates || from == 0f) {
            workspaceOffsetPx = 0f
            return
        }
        workspaceOffsetPx = from
        workspaceAnim = ValueAnimator.ofFloat(from, 0f).apply {
            duration = WORKSPACE_SLIDE_MS
            interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener { workspaceOffsetPx = it.animatedValue as Float }
            start()
        }
    }

    /** Stops any running vertical workspace slide animation. */
    fun stopWorkspaceAnimation() {
        workspaceAnim?.cancel()
        workspaceAnim = null
    }

    /** Zoomed out: a tap picks a page, a swipe up asks to close it, and one down closes the overview. No page has the focus. */
    var overview: Boolean
        get() = zoomedOut
        set(v) {
            if (zoomedOut == v) return
            turn(v)
            if (stops.isNotEmpty()) fly(motion.target ?: rested)
        }

    private fun turn(out: Boolean) {
        zoomedOut = out
        if (out) {
            // Keys mustn't go on to the page that had them.
            requestFocus()
        } else {
            touchHandler.lifted = null
            for (p in pages) p.putBack()
        }
    }

    /** How far below the pages' place the overview's pages begin, in pixels: [StripCaptions.ROOM_DP] of it are the captions'. */
    var overviewTop = 0
        set(v) {
            if (field == v) return
            field = v
            measureStrip()
            place()
        }

    /** What the keyboard and what stands on it cover of the page in front, from [coveredHeight]. For a keyboard that moves, its last place. */
    var covered = 0
        set(v) {
            if (field == v) return
            field = v
            if (!motion.moving) land()
        }

    /** What the banners that stay cover of the pages, but for one with the whole screen. Of every page, so that a terminal has its size before it comes in front. */
    var above = 0
        set(v) {
            if (field == v) return
            field = v
            if (!motion.moving) land()
        }

    private fun clearBanners() {
        for (p in pages) p.above = if (p.full) 0 else above
    }

    /** Whether a finger or a flight moves it. */
    val moving: Boolean get() = motion.moving

    /** Whether a finger does. */
    val dragging: Boolean get() = motion.dragging

    /** The page it flies to, or last came to rest on. */
    val heading: Focus? get() = stops.getOrNull(motion.target ?: rested)

    /** Ends a flight whose rest nobody would see, so that what it lands on counts. */
    fun arrive() {
        if (motion.nearlyThere) finish()
    }

    /**
     * Gives the view focus back to the page in front, if that is to have the keys and nothing but the strip [has] it. Android
     * hands it to the strip when a view lets go of it, and keys would end there.
     */
    fun refocus(has: View?) {
        if (has == null || has === this) pages.getOrNull(rested)?.takeIf { it.focused }?.page?.view?.requestFocus(FOCUS_DOWN, null)
    }

    init {
        pool.bindPlanner {
            PagePool.PlanArgs(
                stops = stops,
                rested = rested,
                position = motion.position,
                target = motion.target,
                moving = motion.moving,
                overview = overview,
                zoom = motion.zoom,
                draggingKept = motion.dragging && kept,
                stripFullscreen = strip?.fullscreen.orEmpty(),
                started = started,
                onScreen = { i -> geometry.onScreen(i, motion.position, motion.zoom) }
            )
        }
        // The view focus is its own when no page may have it, or Android would look for another view to give it to.
        isFocusable = true
        isFocusableInTouchMode = true
        descendantFocusability = FOCUS_BEFORE_DESCENDANTS
        defaultFocusHighlightEnabled = false
        // Focusable, it would otherwise be a thing of its own to a screen reader, over all its pages.
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        setBackgroundColor(colors.backdrop)
    }

    /** What's kept free around a [page], the bar at the bottom among it, and around one with the whole screen: [ShellInsets.padding]'s two cases, in pixels. */
    fun room(page: Sides, fullscreen: Sides) {
        val r = Room(page, fullscreen)
        if (r == room) return
        room = r
        if (!motion.moving) land()
    }

    fun colors(c: ShellColors) {
        if (c == colors) return
        colors = c
        setBackgroundColor(c.backdrop)
        pool.paint(c)
    }

    /** Shows [next], which has to be the newest there is, with all that came of the callbacks so far. [entries] are its live windows'. */
    fun show(next: Strip, entries: Map<WindowKey, WindowEntry>) {
        if (released) return
        val before = stops
        val at = before.getOrNull(rested)
        val fresh = strip?.host != next.host
        strip = next
        stops = next.stops
        pool.sync(next, entries)
        clearBanners()
        if (before != stops) {
            if (!fresh) rested += reanchor(rested.toFloat(), before, stops)
            motion.pagesChanged(if (fresh) emptyList() else before, stops, System.nanoTime().takeIf { motion.zoom < 1f && animates })
            if (motion.sliding) tick()
            measureStrip()
        }
        val focus = stops.indexOf(next.focus).coerceAtLeast(0)
        if (fresh) {
            holding = false
            stopTicking()
            motion.go(focus, System.nanoTime(), restZoom)
            motion.jump(focus)
            place()
            return rest()
        }
        if (destination(next, holding, stops[motion.target ?: rested]) != null) {
            holding = false
            return fly(focus)
        }
        if (motion.moving) {
            place()
            pool.plan()
        } else {
            land()
            // The page that had the focus went, and the next one stands in its place without a flight.
            if (stops[rested] != at) landed()
        }
    }

    // --- Layout ---

    private fun room(page: PageHolder) = if (page.full) laid.fullscreen else laid.page

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(w, h)
        guard("strip: measure") {
            for (p in pages) {
                val r = room(p)
                p.measure(exactly(w - r.left - r.right), exactly(h - r.top - r.bottom))
            }
        }
    }

    private fun exactly(px: Int) = MeasureSpec.makeMeasureSpec(px.coerceAtLeast(0), MeasureSpec.EXACTLY)

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) = guard("strip: layout") {
        measureStrip()
        for (p in pages) {
            val s = room(p)
            p.layout(s.left, s.top, s.left + p.measuredWidth, s.top + p.measuredHeight)
            // All scale about the middle of the others' place, that with the whole screen too.
            p.pivotX = laid.page.left - s.left + geometry.width / 2
            p.pivotY = laid.page.top - s.top + geometry.height / 2
        }
        place()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        // Not now: landing asks for a layout, and this is one.
        if (motion.moving) post { guard("strip: new size") { finish() } }
    }

    private fun measureStrip() {
        val r = laid.page
        geometry = StripGeometry(
            (width - r.left - r.right).coerceAtLeast(0).toFloat(),
            (height - r.top - r.bottom).coerceAtLeast(0).toFloat(),
            StripGeometry.GAP_DP * density,
            stops.size,
            overviewTop.toFloat()
        )
        motion.pitch = geometry.pitch
        // A low screen leaves so little that a touch would do.
        motion.way = geometry.way.coerceAtLeast(BarGesture.WAY_DOWN_DP * density)
    }

    /** Puts the pages where the motion has them. */
    private fun place() {
        // A guest window is a surface of its own: its order among the views wouldn't keep it from being drawn over the wide page.
        val wide = pages.indexOfFirst { it.full }
        val left = (laid.page.left - laid.fullscreen.left).toFloat()
        val right = (laid.page.right - laid.fullscreen.right).toFloat()
        for ((i, p) in pages.withIndex()) {
            p.scaleX = motion.zoom
            p.scaleY = motion.zoom
            p.zoom(motion.zoom)
            p.translationX = geometry.translationX(i, motion.position - motion.shift(i), motion.zoom) +
                if (wide < 0) 0f else geometry.aside(i, wide, left, right, motion.position, motion.zoom)
            p.translationY = geometry.translationY(motion.zoom) + p.lifted + if (motion.zoom < 1f) workspaceOffsetPx else 0f
        }
        invalidate()
        // A page with the whole screen reaches further down. In the overview the pane may lie over that, or a low screen would hide it.
        val under = if (motion.zoom != StripGeometry.OVERVIEW_ZOOM && pages.getOrNull(rested)?.full == true) (laid.page.bottom - laid.fullscreen.bottom) * motion.zoom else 0f
        val zoom = StripZoom(laid.page.top + (geometry.bottom(motion.zoom) + under).roundToInt(), motion.zoom < 1f, motion.leansOut)
        if (zoom != toldZoom) {
            toldZoom = zoom
            callbacks.zoom(zoom)
        }
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (released) return
        if (motion.zoom < 1f) guard("strip: captions") { canvas.withSave { caption(this) } }
        if (pages.withIndex().none { (i, p) -> p.full && geometry.onScreen(i, motion.position, motion.zoom) }) guard("strip: sides") { clearSides(canvas) }
    }

    /** The pages next to the one in front reach under what's beside it: Android's buttons, or a cutout. */
    private fun clearSides(canvas: Canvas) {
        backdrop.color = colors.backdrop
        val r = laid.page
        if (r.left > 0) canvas.drawRect(0f, 0f, r.left.toFloat(), height.toFloat(), backdrop)
        if (r.right > 0) canvas.drawRect((width - r.right).toFloat(), 0f, width.toFloat(), height.toFloat(), backdrop)
    }

    /** Names the pages, over each. */
    private fun caption(canvas: Canvas) {
        val zoom = motion.zoom
        // Over that is Android's status bar.
        canvas.clipRect(0, laid.page.top, width, height)
        val margin = FrameDrawable.MARGIN_DP * density * zoom
        for ((i, p) in pages.withIndex()) {
            if (!geometry.onScreen(i, motion.position, zoom)) continue
            val left = StripGeometry.scaled(p.left.toFloat(), p.pivotX, zoom, p.translationX) + margin
            val top = StripGeometry.scaled(p.top.toFloat(), p.pivotY, zoom, p.translationY) + margin
            captions.draw(canvas, p, left, top, p.width * zoom - 2 * margin, if (i == rested) colors.onSurface else colors.onSurfaceVariant, geometry.shrunk(zoom))
        }
    }

    /** Reports the page in front, and a landing on another one: by then it's open and has its flags. */
    private fun tell() {
        val now = Front(stops[rested], pages[rested].page, pages[rested].full)
        if (now != toldFront) {
            toldFront = now
            callbacks.front(now)
        }
        // [callbacks] may have shown other pages.
        val front = pages[rested]
        if (motion.moving || landedOn === front) return
        landedOn = front
        // Not the launcher's own, whose search field would open the keyboard.
        if (front.page == null) requestFocus()
        callbacks.keyboard(front.page?.keepsKeyboard == true)
    }

    // --- Motion ---

    private val restZoom get() = if (overview) StripGeometry.OVERVIEW_ZOOM else 1f

    /** Somebody would see it move. */
    private val animates get() = started && width > 0 && ValueAnimator.areAnimatorsEnabled()

    private val frame = Choreographer.FrameCallback { now ->
        ticking = false
        if (guard("strip: frame", false) { step(now) }) tick()
    }

    private fun tick() {
        if (ticking) return
        ticking = true
        Choreographer.getInstance().postFrameCallback(frame)
    }

    private fun stopTicking() {
        if (!ticking) return
        ticking = false
        Choreographer.getInstance().removeFrameCallback(frame)
    }

    /** One frame of a flight, or of pages that slide; whether it goes on. */
    private fun step(now: Long): Boolean {
        val flew = motion.target != null
        if (!flew && !motion.sliding) return false
        val more = motion.frame(now)
        place()
        if (motion.target != null) {
            pool.plan()
        } else if (flew) {
            rest()
        }
        return more
    }

    /** Takes the strip to page [i], and to the zoom [overview] asks for. */
    private fun fly(i: Int) {
        motion.go(i, System.nanoTime(), restZoom)
        flying()
    }

    /** A flight has begun: runs it, or ends it at once where nobody would see it. */
    private fun flying() {
        val to = motion.target ?: return
        if (animates) {
            tick()
            pool.plan()
        } else {
            motion.jump(to)
            place()
            rest()
        }
    }

    /** Ends a drag or a flight where it was going. */
    private fun finish() {
        if (!motion.moving) return
        val to = if (motion.dragging) motion.cancel(System.nanoTime()) else motion.target ?: rested
        motion.jump(to)
        place()
        rest()
    }

    /** The strip came to rest. */
    private fun rest() {
        rested = motion.position.roundToInt().coerceIn(stops.indices)
        val at = stops[rested]
        val held = holding
        holding = false
        land()
        if (held) callbacks.settled(at)
        landed()
    }

    /** Tells of a landing, unless the strip was sent on since. */
    private fun landed() {
        if (!zoomedOut && !motion.moving) callbacks.landed(stops[rested])
    }

    /** Lays the pages out for the one in front, and gives it the focus. */
    private fun land() {
        val front = pages.getOrNull(rested) ?: return
        if (laid != room) {
            laid = room
            requestLayout()
        }
        for (p in pages) {
            p.full = p === front && p.key != null && p.key in strip?.fullscreen.orEmpty()
            p.covered = if (p === front) covered else 0
        }
        clearBanners()
        invalidate()
        pool.plan()
    }

    /**
     * A finger on the bar takes the strip, unless one on the strip has it. Then come [drag]s, and [release] or [cancel].
     * For [down] see [StripMotion.grab].
     */
    fun grab(down: Float = motion.way) {
        if (motion.dragging && !byBar) return
        take(down, bar = true)
    }

    private fun take(down: Float = motion.way, bar: Boolean = false) {
        if (stops.isEmpty() || !started || released) return
        byBar = bar
        letDown()
        kept = pages[rested].focused
        motion.grab(down)
        if (!holding) {
            // First: until it's known, [show] would send the strip on to where it was going.
            holding = true
            callbacks.held()
        }
        pool.plan()
    }

    /** The finger is [dx] pixels from where it was at [grab], and [up] pixels over it. */
    fun drag(dx: Float, up: Float = 0f) {
        if (byBar) pull(dx, up)
    }

    private fun pull(dx: Float, up: Float) {
        if (!motion.dragging) return
        val turned = motion.turned
        motion.drag(dx, up)
        if (motion.turned != turned) callbacks.threshold(motion.turned)
        place()
        pool.plan()
    }

    /** The finger let go at [vx] pixels a second along the strip and [up] upwards; 0 for a second finger, which ends a drag too. */
    fun release(vx: Float, up: Float = 0f) {
        if (byBar) letGo(vx, up)
    }

    /** Ends any finger's drag, by where it is. */
    fun settle() = letGo(0f)

    private fun letGo(vx: Float, up: Float = 0f) {
        if (!motion.dragging) return
        val from = "${motion.position} and zoom ${motion.zoom} with $vx,$up px/s"
        val to = motion.release(vx, System.nanoTime(), up)
        val out = motion.leansOut
        Log.i(TAG, "let go at $from: to page $to of ${stops.size}${if (out) " in the overview" else ""}")
        if (out != zoomedOut) {
            turn(out)
            // First: with animations off the flight is over at once, and what comes of its landing asks for the overview.
            callbacks.overview(out, stops[to])
        }
        flying()
    }

    /** The touch was taken away: back to where it began. */
    fun cancel() {
        if (byBar) takeBack()
    }

    private fun takeBack() {
        if (!motion.dragging) return
        motion.cancel(System.nanoTime())
        flying()
    }

    // --- Touch ---

    /** A swipe from an edge is the strip's. */
    internal val swipes: Boolean get() = edges && pages.getOrNull(rested).let { it?.full != true && it?.page?.edgeSwipes != false }

    /** What a touch goes to: the live view of the page in front, or the holder that stands there without one. */
    private fun touched(): Any? = pages.getOrNull(rested)?.takeIf { !motion.moving && !overview }?.let { it.page ?: it }

    internal val hold: EdgeHold<MotionEvent> get() = touchHandler.hold

    override fun dispatchTouchEvent(e: MotionEvent): Boolean = touchHandler.dispatchTouchEvent(e)

    /** Does what a touch on the strip asks for, but not while a finger on the bar drags it. */
    internal fun act(action: StripAction) {
        if (motion.dragging && byBar) return
        when (action) {
            StripAction.None -> {}

            StripAction.Grab -> take()

            is StripAction.Drag -> pull(action.dx, action.up)

            is StripAction.Release -> letGo(action.vx, action.up)

            StripAction.Settle -> settle()

            StripAction.Cancel -> takeBack()

            is StripAction.Lift -> lift(action)

            is StripAction.Drop -> if (action.close) throwOut() else letDown()

            is StripAction.Tap -> {
                val closeKey = closeButtonAt(action.x, action.y)
                if (closeKey != null) {
                    settle()
                    callbacks.close(closeKey)
                } else {
                    val at = pageAt(action.x, action.y)?.let(stops::get)
                    settle()
                    at?.let(callbacks::go)
                }
            }

            is StripAction.WorkspaceDrag -> callbacks.workspaceDrag(action.dy)

            is StripAction.WorkspaceRelease -> callbacks.workspaceRelease(action.dy, action.vy)

            StripAction.WorkspaceCancel -> callbacks.workspaceCancel()
        }
    }

    /** The window key whose overview caption close button contains ([x], [y]) in strip-local coordinates, or null. */
    private fun closeButtonAt(x: Float, y: Float): WindowKey? {
        if (!overview) return null
        val zoom = motion.zoom
        val margin = FrameDrawable.MARGIN_DP * density * zoom
        for ((i, p) in pages.withIndex()) {
            val key = p.key ?: continue
            if (p.entry?.close == null) continue
            if (!geometry.onScreen(i, motion.position, zoom)) continue
            val left = StripGeometry.scaled(p.left.toFloat(), p.pivotX, zoom, p.translationX) + margin
            val top = StripGeometry.scaled(p.top.toFloat(), p.pivotY, zoom, p.translationY) + margin
            val cardWidth = p.width * zoom - 2 * margin
            if (StripCaptions.closeHitRect(left, top, cardWidth, density).contains(x + laid.page.left, y)) return key
        }
        return null
    }

    /** The lifted page goes back to its place. */
    private fun letDown() {
        touchHandler.lifted?.putBack()
        touchHandler.lifted = null
    }

    /** The lifted page is thrown out, and its window asked to close. */
    private fun throwOut() {
        val page = touchHandler.lifted?.takeIf { it.entry?.close != null } ?: return letDown()
        touchHandler.lifted = null
        page.flyOff(-(page.height * motion.zoom + laid.page.top + overviewTop)) { page.key?.let(callbacks::close) }
    }

    private fun pageAt(x: Float, y: Float) = geometry.pageAt(x, y - laid.page.top - if (motion.zoom < 1f) workspaceOffsetPx else 0f, motion.position, motion.zoom, motion::shift)

    private fun onCard(x: Float, y: Float) = geometry.onCard(x, y - laid.page.top - workspaceOffsetPx, motion.position, motion.zoom, StripCaptions.ROOM_DP * density, motion::shift)

    private fun lift(l: StripAction.Lift) {
        if (!overview) return
        if (!touchHandler.lifting) {
            touchHandler.lifting = true
            touchHandler.lifted = pageAt(l.x, l.y)?.let(pages::get)
            touchHandler.lifted?.closing = false
            // Not before: it moves the pages, where animations are off.
            settle()
        }
        val page = touchHandler.lifted ?: return
        val closes = page.entry?.close != null
        // One that can't be closed resists.
        page.lift(if (closes) l.dy else l.dy * StripMotion.RESISTANCE, closeAt = if (closes) geometry.height * motion.zoom * CLOSE_PART else 0f)
        if (page.closing == (closes && l.far)) return
        page.closing = !page.closing
        callbacks.threshold(page.closing)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean = guard("strip: intercept", false) {
        touchHandler.touched(ev)
        (touchHandler.touch.taken || hold.swipe) && ev.actionMasked != MotionEvent.ACTION_UP && ev.actionMasked != MotionEvent.ACTION_CANCEL
    }

    // A page that scrolls sideways mustn't keep the strip from its edge.
    override fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
        if (!disallowIntercept || !touchHandler.touch.waiting) super.requestDisallowInterceptTouchEvent(disallowIntercept)
    }

    @SuppressLint("ClickableViewAccessibility") // The pages are clickable themselves in the overview.
    override fun onTouchEvent(event: MotionEvent): Boolean = guard("strip: touch", true) {
        // The first event has been through onInterceptTouchEvent.
        if (event.actionMasked != MotionEvent.ACTION_DOWN) {
            touchHandler.touched(event)
        } else if (!touchHandler.touch.taken && !hold.swipe) {
            Log.i(TAG, "no page took the touch at ${event.x.toInt()},${event.y.toInt()}")
        }
        true
    }

    // --- Lifecycle ---

    /** Android wants memory back. The stills go, and with the activity stopped every live view but the front page's. */
    fun trim() {
        captions.trim()
        pool.trim(started, rested)
        pool.plan()
    }

    /** Lets go of every page, for good, and reports nothing more. */
    fun dispose() {
        released = true
        holding = false
        stopTicking()
        stopWorkspaceAnimation()
        touchHandler.dispose()
        pool.dispose()
        captions.dispose()
    }

    private companion object {
        const val TAG = "shell"

        /** The part of its height after which a page of the overview is closed. */
        const val CLOSE_PART = 1 / 3f

        /** Duration of vertical workspace snap animation in the overview. */
        const val WORKSPACE_SLIDE_MS = 180L
    }
}
