package dev.nickolaj.pocketnix.ui.shell

import kotlin.math.abs

/** Tells a swipe inward from the strip's left or right edge from a touch meant for the page. One touch at a time, in pixels. */
class EdgeGesture(private val density: Float) {
    // 1 from the left edge, -1 from the right, 0 when it isn't an edge swipe.
    private var inward = 0
    private var downX = 0f
    private var downY = 0f

    /** The touch under way may yet become an edge swipe. */
    val waiting: Boolean get() = inward != 0

    /** A touch began. [enabled] is false with the edges' setting off and while the page has the whole screen; a mouse is no [finger]. */
    fun down(x: Float, y: Float, width: Float, finger: Boolean, enabled: Boolean) {
        val zone = EDGE_DP * density
        inward = when {
            !finger || !enabled -> 0
            x < zone -> 1
            x > width - zone -> -1
            else -> 0
        }
        downX = x
        downY = y
    }

    /** It isn't an edge swipe: a second finger came, or the touch ended. */
    fun stop() {
        inward = 0
    }

    /** True once, when the strip is to take the touch from the page. The drag starts at [x]. */
    fun move(x: Float, y: Float): Boolean {
        if (inward == 0) return false
        val trigger = TRIGGER_DP * density
        val dx = (x - downX) * inward
        val dy = abs(y - downY)
        val taken = dx > trigger && dx >= dy
        if (taken || dy > trigger || dx < -trigger) inward = 0
        return taken
    }

    companion object {
        const val EDGE_DP = 24
        const val TRIGGER_DP = 12
    }
}
