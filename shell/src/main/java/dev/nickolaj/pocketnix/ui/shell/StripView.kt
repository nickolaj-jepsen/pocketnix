package dev.nickolaj.pocketnix.ui.shell

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import android.view.InputDevice
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewGroup
import androidx.core.graphics.withSave
import dev.nickolaj.pocketnix.core.WindowEntry
import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.WindowKind
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.PageFlags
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
    private val activity: Context,
    launcher: View,
    private var colors: ShellColors,
    private val callbacks: StripCallbacks,
    icons: WindowIcons,
    private val density: Float = activity.resources.displayMetrics.density
) : ViewGroup(activity) {
    private data class Room(val page: Sides, val fullscreen: Sides)

    private val motion = StripMotion(density)
    private val touch = StripTouch(density)
    private val hold = EdgeHold<MotionEvent>(density, ::touchable)
    private val holdEnds = Runnable { guard("strip: the edge's touch") { handOn(hold.end()) } }
    private val stills = StillCache<WindowKey, Bitmap>()
    private val holders = HashMap<WindowKey, PageHolder>()
    private val owner = Owner()
    private val launcherHolder = PageHolder(activity, null, density, colors, owner, launcher)

    private val captions = StripCaptions(activity, density, icons, ::invalidate)
    private val backdrop = Paint()

    private var strip: Strip? = null
    private var stops: List<Focus> = emptyList()

    // Of each of [stops].
    private var pages: List<PageHolder> = emptyList()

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

    // What a swipe up in the overview began on: only the page it finds first, though that one may go under the finger.
    private var lifting = false
    private var lifted: PageHolder? = null
    private var velocity: VelocityTracker? = null
    private var ticking = false
    private var planning = false
    private var planAgain = false
    private var released = false

    /** The activity is started. While it isn't, the strip is at rest and no page is visible. */
    var started = false
        set(v) {
            if (field == v) return
            field = v
            if (!v) {
                forgetHeld()
                finish()
                motion.stopSliding()
                place()
            }
            plan()
        }

    /** A swipe from the left or right edge moves the strip, but for a page with the whole screen. */
    var edges = true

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
            lifted = null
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

    init {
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
        launcherHolder.paint(c)
        for (h in holders.values) h.paint(c)
    }

    /** Shows [next], which has to be the newest there is, with all that came of the callbacks so far. [entries] are its live windows'. */
    fun show(next: Strip, entries: Map<WindowKey, WindowEntry>) {
        if (released) return
        val before = stops
        val at = before.getOrNull(rested)
        val fresh = strip?.host != next.host
        strip = next
        stops = next.stops
        hold(next, entries)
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
            plan()
        } else {
            land()
            // The page that had the focus went, and the next one stands in its place without a flight.
            if (stops[rested] != at) landed()
        }
    }

    /** Has a holder for each of [stops], and none for a window that's gone. */
    private fun hold(next: Strip, entries: Map<WindowKey, WindowEntry>) {
        val keys = next.shown.mapNotNull { it.current?.key }
        for (key in holders.keys - keys.toSet()) {
            val gone = holders.remove(key) ?: continue
            if (lifted === gone) lifted = null
            gone.drop()
            gone.stopLift()
            removeView(gone)
            stills.remove(key)
        }
        pages = keys.map { key ->
            holders.getOrPut(key) { PageHolder(activity, key, density, colors, owner).also(::added) }.apply { entry = entries[key] }
        } + launcherHolder
        if (launcherHolder.parent == null) added(launcherHolder)
    }

    private fun added(page: PageHolder) {
        page.onLifted = ::place
        addView(page)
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
            p.translationY = geometry.translationY(motion.zoom) + p.lifted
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

    // --- Pages ---

    private inner class Owner : PageHolder.Owner {
        override fun changed() = plan()

        override fun still(key: WindowKey) = stills[key]

        override fun keep(key: WindowKey, still: Bitmap) {
            for (k in stills.put(key, still)) holders[k]?.refresh()
        }

        override fun fullscreen(key: WindowKey, on: Boolean) = callbacks.fullscreen(key, on)

        override fun picked(page: PageHolder) {
            stops.getOrNull(pages.indexOf(page))?.let(callbacks::go)
        }

        override fun close(page: PageHolder) {
            page.key?.let(callbacks::close)
        }
    }

    /** Gives the pages the live views and the flags that [pagePlan] has for them. */
    private fun plan() {
        // Opening one or letting one go can lead back here.
        planAgain = true
        if (planning || released || pages.isEmpty()) return
        planning = true
        try {
            while (planAgain) {
                planAgain = false
                planOnce()
            }
        } finally {
            planning = false
        }
        tell()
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

    private fun planOnce() {
        // A page that asks for the screen as it opens leads to [show], and so to other pages.
        val pages = pages

        fun indexes(which: (PageHolder) -> Boolean): Set<Int> = pages.indices.filterTo(LinkedHashSet()) { which(pages[it]) }

        val guests = indexes { it.key?.kind == WindowKind.WINDOW || it.key?.kind == WindowKind.DESKTOP }
        val live = indexes { it.live }
        // The one in front has it once the strip rests, along with its size.
        val fullscreen = indexes { it.full || (it !== pages[rested] && it.key != null && it.key in strip?.fullscreen.orEmpty()) }
        val wanted = pagePlan(
            PageInputs(
                count = pages.size,
                settled = rested,
                position = motion.position,
                target = motion.target,
                moving = motion.moving,
                overview = overview,
                zoomed = motion.zoom < 1f,
                kept = motion.dragging && kept,
                guests = guests,
                warm = live,
                drawn = indexes { it.drawn },
                fullscreen = fullscreen,
                started = started
            )
        )
        val launcher = pages.lastIndex
        val steps = pageSteps(wanted.keys.filter { it != launcher && !pages[it].failed }, live - launcher, indexes { it.leaving }, guests, started)
        for (i in steps.stay) pages[i].stay()
        for ((i, p) in pages.withIndex()) {
            if (i !in wanted) p.failed = false
            p.reach = when {
                overview -> if (geometry.onScreen(i, motion.position, motion.zoom)) PageHolder.Reach.CARD else PageHolder.Reach.HIDDEN
                i == rested -> PageHolder.Reach.PAGE
                else -> PageHolder.Reach.HIDDEN
            }
        }
        // What loses the focus hears it before what gets it.
        val flags = pages.withIndex().associate { (i, p) -> p to (wanted[i] ?: PageFlags(fullscreen = i in fullscreen)) }
        for ((p, f) in flags) if (!f.focused) p.flags(f)
        for (i in steps.leave) pages[i].leave()
        for (i in steps.open) {
            // [show] had [plan] go round again, and one of these may be gone for good.
            if (pages !== this.pages) return
            pages[i].open()
            pages[i].flags(flags.getValue(pages[i]))
        }
        for ((p, f) in flags) if (f.focused) p.flags(f)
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
            plan()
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
            plan()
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
        invalidate()
        plan()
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
        plan()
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
        plan()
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
    private val swipes get() = edges && pages.getOrNull(rested)?.full != true

    private fun finger(e: MotionEvent) = !e.isFromSource(InputDevice.SOURCE_MOUSE) && e.getToolType(0) != MotionEvent.TOOL_TYPE_MOUSE

    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            forgetHeld()
            if (!guard("strip: hold", false) { holds(e) }) return super.dispatchTouchEvent(e)
        } else if (!hold.holding) {
            return super.dispatchTouchEvent(e)
        } else {
            guard("strip: the edge's touch") { held(e) }
        }
        return true
    }

    /** The page that a touch goes to. */
    private fun touchable(): PageHolder? = pages.getOrNull(rested)?.takeIf { !motion.moving && !overview }

    private fun holds(e: MotionEvent): Boolean {
        arrive()
        // It catches a strip that moves, and in the overview no page gets a touch.
        val may = swipes && touchable() != null
        if (!hold.down(MotionEvent.obtain(e), e.x - laid.page.left, e.y, geometry.width, finger(e), may)) return false
        postDelayed(holdEnds, (EdgeHold.LONGEST_MS - (SystemClock.uptimeMillis() - e.eventTime)).coerceAtLeast(0))
        return true
    }

    private fun held(e: MotionEvent) = when (e.actionMasked) {
        MotionEvent.ACTION_MOVE -> handOn(hold.move(MotionEvent.obtain(e), e.x - laid.page.left, e.y))
        MotionEvent.ACTION_CANCEL -> forgetHeld()
        else -> handOn(hold.end(MotionEvent.obtain(e)))
    }

    /** Goes through what was held as if it came now, but for its times. */
    private fun handOn(events: List<MotionEvent>) {
        if (events.isEmpty()) return
        removeCallbacks(holdEnds)
        for (e in events) {
            if (!hold.lost) super.dispatchTouchEvent(e)
            e.recycle()
        }
    }

    private fun forgetHeld() {
        removeCallbacks(holdEnds)
        hold.drop().forEach(MotionEvent::recycle)
    }

    private fun down(e: MotionEvent): StripAction {
        velocity?.recycle()
        velocity = VelocityTracker.obtain()
        lifting = false
        arrive()
        val action = touch.down(e.x - laid.page.left, e.y, geometry.width, finger(e), swipes, motion.moving, overview)
        if (touch.waiting) Log.i(TAG, "a touch at the edge, ${e.x.toInt()},${e.y.toInt()} of $width")
        return action
    }

    private fun read(e: MotionEvent): StripAction {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) return down(e).also { velocity?.addMovement(e) }
        velocity?.addMovement(e)
        touch.closeAt = geometry.height * motion.zoom * CLOSE_PART
        val waited = touch.waiting
        val action = when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> touch.move(e.x - laid.page.left, e.y)
            MotionEvent.ACTION_POINTER_DOWN -> touch.secondFinger()
            MotionEvent.ACTION_UP -> touch.up(e.y, speed { xVelocity }, speed { yVelocity })
            MotionEvent.ACTION_CANCEL -> touch.cancel()
            else -> StripAction.None
        }
        if (waited && !touch.waiting) {
            Log.i(TAG, "the edge touch ${if (action == StripAction.Grab) "is a swipe" else "is the page's"} at ${e.x.toInt()},${e.y.toInt()}, ${MotionEvent.actionToString(e.actionMasked)}")
        }
        return action
    }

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
                val at = pageAt(action.x, action.y)?.let(stops::get)
                settle()
                at?.let(callbacks::go)
            }
        }
    }

    /** The finger's speed, in pixels a second. */
    private fun speed(along: VelocityTracker.() -> Float): Float {
        val v = velocity ?: return 0f
        v.computeCurrentVelocity(1000)
        return v.along()
    }

    /** The lifted page goes back to its place. */
    private fun letDown() {
        lifted?.putBack()
        lifted = null
    }

    /** The lifted page is thrown out, and its window asked to close. */
    private fun throwOut() {
        val page = lifted?.takeIf { it.entry?.close != null } ?: return letDown()
        lifted = null
        page.flyOff(-(page.height * motion.zoom + laid.page.top + overviewTop)) { page.key?.let(callbacks::close) }
    }

    private fun pageAt(x: Float, y: Float) = geometry.pageAt(x, y - laid.page.top, motion.position, motion.zoom, motion::shift)

    private fun lift(l: StripAction.Lift) {
        if (!overview) return
        if (!lifting) {
            lifting = true
            lifted = pageAt(l.x, l.y)?.let(pages::get)
            lifted?.closing = false
            // Not before: it moves the pages, where animations are off.
            settle()
        }
        val page = lifted ?: return
        val closes = page.entry?.close != null
        // One that can't be closed resists.
        page.lift(if (closes) l.dy else l.dy * StripMotion.RESISTANCE)
        if (page.closing == (closes && l.far)) return
        page.closing = !page.closing
        callbacks.threshold(page.closing)
    }

    private fun touched(e: MotionEvent) {
        act(read(e))
        if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) {
            velocity?.recycle()
            velocity = null
        }
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean = guard("strip: intercept", false) {
        touched(ev)
        (touch.taken || hold.swipe) && ev.actionMasked != MotionEvent.ACTION_UP && ev.actionMasked != MotionEvent.ACTION_CANCEL
    }

    // A page that scrolls sideways mustn't keep the strip from its edge.
    override fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
        if (!disallowIntercept || !touch.waiting) super.requestDisallowInterceptTouchEvent(disallowIntercept)
    }

    @SuppressLint("ClickableViewAccessibility") // The pages are clickable themselves in the overview.
    override fun onTouchEvent(event: MotionEvent): Boolean = guard("strip: touch", true) {
        // The first event has been through onInterceptTouchEvent.
        if (event.actionMasked != MotionEvent.ACTION_DOWN) {
            touched(event)
        } else if (!touch.taken && !hold.swipe) {
            Log.i(TAG, "no page took the touch at ${event.x.toInt()},${event.y.toInt()}")
        }
        true
    }

    // --- Lifecycle ---

    /** Android wants memory back. The stills go, and with the activity stopped every live view but the front page's. */
    fun trim() {
        stills.clear()
        captions.trim()
        for ((i, p) in pages.withIndex()) if (!started && i != rested) p.drop()
        for (h in holders.values) h.refresh()
        plan()
    }

    /** Lets go of every page, for good, and reports nothing more. */
    fun dispose() {
        released = true
        holding = false
        stopTicking()
        forgetHeld()
        velocity?.recycle()
        velocity = null
        for (p in pages) p.stopLift()
        for (h in holders.values) h.drop()
        stills.clear()
        captions.dispose()
    }

    private companion object {
        const val TAG = "shell"

        /** The part of its height after which a page of the overview is closed. */
        const val CLOSE_PART = 1 / 3f
    }
}
