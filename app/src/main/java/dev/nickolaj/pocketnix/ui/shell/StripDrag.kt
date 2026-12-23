package dev.nickolaj.pocketnix.ui.shell

import kotlin.math.abs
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
