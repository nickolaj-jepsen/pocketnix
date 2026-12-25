package dev.nickolaj.pocketnix.ui.shell

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sign

/**
 * The strip's motion: it follows a finger, then springs to a page, at full size or in the overview. Positions are [StripGeometry]'s. Times are in
 * nanoseconds of one clock, which the caller reads.
 */
class StripMotion(private val density: Float) {
    var position = 0f
        private set
    var zoom = 1f
        private set

    /** [StripGeometry.pitch]. */
    var pitch = 1f

    /** How far a finger goes up to take the pages from full size to the overview, in pixels. */
    var way = 1f

    /** The index of the last page. */
    var last = 0
        private set

    // Where the strip would be under the finger if its ends didn't resist, at the start of the drag.
    private var grabbed: Float? = null

    // The page the drag began on. A page inserted beside it can part it from [grabbed], which goes with the one under the finger.
    private var home = 0

    // How far it was on its way to the overview at the start of the drag, and how much further the finger took it: 1 is all of it.
    private var grabbedOut = 0f
    private var pulled = 0f
    private var wayDown = 1f
    private val pull = Pull(density)

    /** The finger has gone far enough for the other zoom: let go of slowly now, the strip goes there. */
    var turned = false
        private set
    private var flight: Flight? = null
    private var slide: Slide? = null
    private var restZoom = 1f

    // When [position] and [zoom] were right.
    private var clock = 0L

    val dragging: Boolean get() = grabbed != null
    val moving: Boolean get() = dragging || flight != null

    /** Pages still slide to where one that went has left room. They do so at rest and under a finger too. */
    val sliding: Boolean get() = slide != null

    /** The page it flies to; null under a finger and at rest. */
    val target: Int? get() = flight?.to

    /** Let go of slowly now, it goes to the overview. Without a finger: it's there, or flies there. */
    val leansOut: Boolean get() = (restZoom < 1f) != turned

    /** What is left of the flight is too little to be caught: a touch now is meant for the page. */
    val nearlyThere: Boolean
        get() {
            val f = flight ?: return false
            val near = NEAR_DP * density
            // By its speed too: a fling passes its page before it comes back to it.
            val t = f.seconds(clock)
            val speed = f.speed(t) / STIFFNESS
            val zooming = f.zoomSpeed(t) / STIFFNESS
            return maxOf(abs(position - f.to), abs(speed)) * step() < near && maxOf(abs(zoom - f.zoomTo), abs(zooming)) * pitch < near
        }

    // Critically damped: it passes the target only with a fling's speed.
    private data class Flight(val from: Float, val speed: Float, val to: Int, val zoomFrom: Float, val zoomSpeed: Float, val zoomTo: Float, val start: Long) {
        fun seconds(now: Long) = ((now - start) / 1e9f).coerceAtLeast(0f)

        fun position(t: Float) = to + (from - to + push * t) * exp(-STIFFNESS * t)

        fun speed(t: Float) = (speed - STIFFNESS * push * t) * exp(-STIFFNESS * t)

        fun zoom(t: Float) = zoomTo + (zoomFrom - zoomTo + zoomPush * t) * exp(-STIFFNESS * t)

        fun zoomSpeed(t: Float) = (zoomSpeed - STIFFNESS * zoomPush * t) * exp(-STIFFNESS * t)

        private val push get() = speed + STIFFNESS * (from - to)
        private val zoomPush get() = zoomSpeed + STIFFNESS * (zoomFrom - zoomTo)
    }

    /** Pages that begin [from] pages from their places. */
    private data class Slide(val from: List<Float>, val start: Long, val now: Long = start) {
        private val left: Float get() = ((now - start) / 1e9f).coerceAtLeast(0f).let { (1 + STIFFNESS * it) * exp(-STIFFNESS * it) }

        fun shift(page: Int) = (from.getOrNull(page) ?: 0f) * left

        fun over(step: Float) = from.indices.all { abs(shift(it)) * step < REST_PX }
    }

    /** How far [page] stands from its place, in pages. */
    fun shift(page: Int): Float = slide?.shift(page) ?: 0f

    /** Puts pages that slide in their places. */
    fun stopSliding() {
        slide = null
    }

    private fun step() = (pitch * zoom).coerceAtLeast(1f)

    /** A finger takes the strip, at rest or in flight. [down] is [way] for a finger that goes down from here. */
    fun grab(down: Float = way) {
        flight = null
        turned = false
        pulled = 0f
        pull.begin()
        wayDown = down
        val out = (1 - zoom) / (1 - OVERVIEW)
        grabbedOut = if (out > 1) 1 + (out - 1) / RESISTANCE else out
        grabbed = when {
            position < 0 -> position / RESISTANCE
            position > last -> last + (position - last) / RESISTANCE
            else -> position
        }
        home = position.roundToInt().coerceIn(0, last)
    }

    /** The finger is [dx] pixels from where it was at [grab], and [up] pixels over it. */
    fun drag(dx: Float, up: Float = 0f) {
        val from = grabbed ?: return
        pull.to(up)
        pulled = up / wayFor(up)
        turned = turn(pulled) >= if (turned) TURN_BACK else TURN
        val out = (grabbedOut + pulled).coerceAtLeast(0f)
        zoom = 1 - (1 - OVERVIEW) * if (out > 1) 1 + (out - 1) * RESISTANCE else out
        // After the zoom: the page under the finger stays there.
        val p = from - dx / step()
        position = when {
            p < 0 -> p * RESISTANCE
            p > last -> last + (p - last) * RESISTANCE
            else -> p
        }
    }

    private fun wayFor(up: Float) = (if (up < 0) wayDown else way).coerceAtLeast(1f)

    /** What of [up] goes to the other zoom. */
    private fun turn(up: Float) = if (restZoom < 1f) -up else up

    /**
     * The finger let go at [vx] pixels a second along the strip and [up] upwards. Returns the page the strip flies to, any
     * number of pages away; [leansOut] tells the zoom.
     */
    fun release(vx: Float, now: Long, up: Float = 0f): Int {
        val from = grabbed ?: return target ?: position.roundToInt()
        // The pages go no further down than full size: a speed that way takes nothing from the one sideways.
        val v = if (carry(vx, if (give(up) == 0f) 0f else up / STEEP, density) != 0f) -vx / step() else 0f
        val to = if (v == 0f) position.roundToInt() else flingTarget(from, v)
        val flick = turn(carry(up, vx, density))
        val end = pull.end(up, vx)
        // Never against the flick, however far the finger had gone.
        if (flick != 0f) turned = flick > 0 && (turned || turn(end / wayFor(end)) > TURN)
        val zooming = if (up.isFinite()) -(1 - OVERVIEW) * up / wayFor(if (pulled != 0f) pulled else up) * give(up) else 0f
        fly(to, v, now, if (leansOut) OVERVIEW else 1f, zooming)
        return to.coerceIn(0, last)
    }

    /** How much of a finger's speed the zoom has. */
    private fun give(up: Float): Float {
        val out = grabbedOut + pulled
        return when {
            out < 0 || (out == 0f && up < 0) -> 0f
            out > 1 || (out == 1f && up > 0) -> RESISTANCE
            else -> 1f
        }
    }

    private fun flingTarget(from: Float, v: Float): Int {
        val projected = (position + v * PROJECTION_S).roundToInt()
        // Never back against the fling, however far the finger had gone the other way.
        val to = if (v > 0) maxOf(projected, ceil(position).toInt()) else minOf(projected, floor(position).toInt())
        // A fling always gets somewhere, though the finger caught the strip a hair before the page it was landing on.
        val landing = abs(from - home) < LANDING
        return if (landing && to == home && sign(position - from) == sign(v)) to + sign(v).toInt() else to
    }

    /** The touch was taken away: back to the page it was grabbed on. Returns that page. */
    fun cancel(now: Long): Int {
        if (grabbed == null) return target ?: position.roundToInt()
        fly(home, 0f, now, restZoom)
        return home
    }

    /** Springs to page [to] and [zoomTo], from any finger and at the speed it has. */
    fun go(to: Int, now: Long, zoomTo: Float = restZoom) {
        val f = flight
        val t = f?.seconds(now) ?: 0f
        fly(to, f?.speed(t) ?: 0f, now, zoomTo, f?.zoomSpeed(t) ?: 0f)
    }

    private fun fly(to: Int, speed: Float, now: Long, zoomTo: Float, zoomSpeed: Float = 0f) {
        grabbed = null
        turned = false
        restZoom = zoomTo
        clock = now
        // Any faster it would go past, and the pages grow over their full size.
        val most = STIFFNESS * (zoomTo - zoom)
        val zooming = if (sign(zoomSpeed) == sign(most) && abs(zoomSpeed) > abs(most)) most else zoomSpeed
        flight = Flight(position, speed, to.coerceIn(0, last), zoom, zooming, zoomTo, now)
    }

    /** Rests on page [to] at once. */
    fun jump(to: Int) {
        grabbed = null
        turned = false
        flight = null
        position = to.coerceIn(0, last).toFloat()
        zoom = restZoom
    }

    /** Moves what flies or slides on to [now]. False once nothing does. */
    fun frame(now: Long): Boolean {
        slide = slide?.copy(now = now)?.takeUnless { it.over(step()) }
        flight?.let { fly(it, now) }
        return flight != null || sliding
    }

    private fun fly(f: Flight, now: Long) {
        val t = f.seconds(now)
        clock = now
        position = f.position(t)
        zoom = f.zoom(t)
        val there = t > MIN_FLIGHT_S && abs(position - f.to) * step() < REST_PX && abs(zoom - f.zoomTo) < REST_ZOOM
        if (there || t > MAX_FLIGHT_S) jump(f.to)
    }

    /**
     * The pages [before] became [after]. What stands in front stays put, and a flight and a [cancel] still end on the page
     * they had. With [slideAt], the time now, the pages beside one that went slide together from where they stand.
     */
    fun <T> pagesChanged(before: List<T>, after: List<T>, slideAt: Long? = null) {
        val stood = before.indices.map { it - position + shift(it) }
        fun moved(page: Int) = (page + reanchor(page.toFloat(), before, after)).coerceIn(0, last)
        last = after.lastIndex.coerceAtLeast(0)
        val by = reanchor(position, before, after)
        position += by
        grabbed = grabbed?.plus(by)
        home = moved(home)
        flight = flight?.let { f ->
            val to = moved(f.to)
            // Another distance to go needs a new spring: this one would jump.
            val t = f.seconds(clock)
            if (to == f.to + by) f.copy(from = f.from + by, to = to) else Flight(position, f.speed(t), to, zoom, f.zoomSpeed(t), f.zoomTo, clock)
        }
        if (!moving) position = position.coerceIn(0f, last.toFloat())
        val went = sliding || !after.containsAll(before)
        slide = null
        if (slideAt == null || !went) return
        val from = after.mapIndexed { i, page -> before.indexOf(page).let { if (it < 0) 0f else stood[it] - (i - position) } }
        if (from.any { it != 0f }) slide = Slide(from, slideAt)
    }

    companion object {
        /** How much of the finger's way the strip follows past its ends. */
        const val RESISTANCE = 0.25f
        const val MIN_FLING_DP = 350

        /** How long a fling is taken to go on at its speed, to choose the page and the zoom. */
        const val PROJECTION_S = 0.18f

        /** The part of the way between the zooms after which it goes to the other one, and the part under which it no longer does. */
        const val TURN = 1 / 3f
        const val TURN_BACK = 1 / 4f

        /** How many times faster up or down than sideways a finger goes when its speed sideways is only a slant. */
        const val STEEP = 2f

        /** How much further a finger at [speed] pixels a second counts as gone. 0 when it's slow, or goes faster [across]. */
        fun carry(speed: Float, across: Float, density: Float): Float = if (speed.isFinite() && abs(speed) >= MIN_FLING_DP * density && !(abs(across) > abs(speed))) speed * PROJECTION_S else 0f

        private const val OVERVIEW = StripGeometry.OVERVIEW_ZOOM

        /** How near a page, in pages, a strip caught in flight counts as there. */
        private const val LANDING = 0.1f
        private const val NEAR_DP = 8
        private const val STIFFNESS = 16f
        private const val MIN_FLIGHT_S = 0.1f
        private const val MAX_FLIGHT_S = 1.5f
        private const val REST_PX = 0.5f
        private const val REST_ZOOM = 0.001f
    }
}
