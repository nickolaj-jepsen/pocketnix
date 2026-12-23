package dev.nickolaj.pocketnix.ui.shell

import kotlin.math.abs

/** Tells a swipe up from the bottom edge, which brings the bar over a page with the whole screen, from a touch meant for the page. In pixels. */
internal class RevealGesture(density: Float) {
    private val trigger = TRIGGER_DP * density
    private var downX = 0f
    private var downY = 0f

    /** The touch under way may yet become the swipe. */
    var waiting = false
        private set

    /** A touch began. [bottom] is where the screen ends and [zone] how far over that a swipe may begin; a mouse is no [finger]. */
    fun down(x: Float, y: Float, bottom: Float, zone: Float, finger: Boolean) {
        waiting = finger && y >= bottom - zone
        downX = x
        downY = y
    }

    /** It isn't the swipe: a second finger came, or the touch ended. */
    fun stop() {
        waiting = false
    }

    /** True once, when the touch is to be taken from the page. */
    fun move(x: Float, y: Float): Boolean {
        if (!waiting) return false
        val up = downY - y
        val side = abs(x - downX)
        val taken = up > trigger && up >= side
        if (taken || side > trigger) waiting = false
        return taken
    }

    companion object {
        /** Over what Android keeps for its own gesture. */
        const val EDGE_DP = 24
        private const val TRIGGER_DP = 24
    }
}
