package dev.nickolaj.pocketnix.ui.shell

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign

/** Measures a drag that moves the strip along and zooms it, from where the strip was taken. Pixels. */
internal class StripDrag(private val density: Float) {
    private var startX = 0f
    private var startY = 0f

    var sideways = false
        private set

    fun begin(x: Float, y: Float, sideways: Boolean) {
        startX = x
        startY = y
        this.sideways = sideways
    }

    fun along(x: Float): Float = x - startX

    /** How far the finger is up; negative for down. The first [WOBBLE_DP] don't count in a drag that began sideways. */
    fun up(y: Float): Float {
        val up = startY - y
        val free = if (sideways) WOBBLE_DP * density else 0f
        return if (abs(up) <= free) 0f else up - sign(up) * free
    }

    /** What counts of the speed [vy], which is a view's and so negative for up. Up is positive here, as in [up]. */
    fun upSpeed(y: Float, vy: Float): Float = if (sideways && up(y) == 0f) 0f else 0f - vy

    companion object {
        /** How far a swipe along the strip may go up or down before it zooms, in dp. */
        const val WOBBLE_DP = 24
    }
}

/** Tells where a finger that goes up and down is taken to be going when it lets go, in pixels over where the drag began. */
internal class Pull(private val density: Float) {
    private val slop = BarGesture.SLOP_DP * density
    private var up = 0f
    private var before = 0f
    private var highest = 0f
    private var lowest = 0f

    /** The finger had gone up by [before] when the drag began. */
    fun begin(before: Float = 0f) {
        up = 0f
        this.before = before
        highest = before
        lowest = before
    }

    fun to(up: Float) {
        this.up = up
        highest = max(highest, before + up)
        lowest = min(lowest, before + up)
    }

    /**
     * Let go at [speed] upwards, and [across] sideways. A finger that hurries back to where it began cancels: its speed
     * doesn't take it past there, nor any further when it has only just come past.
     */
    fun end(speed: Float, across: Float): Float {
        val on = StripMotion.carry(speed, across, density)
        val way = sign(on)
        val gone = up * way
        val back = (if (on > 0) -lowest else highest) > slop
        val end = gone + abs(on)
        return when {
            on == 0f -> up
            back && gone <= slop -> way * min(end, max(gone, 0f))
            else -> way * end
        }
    }
}
