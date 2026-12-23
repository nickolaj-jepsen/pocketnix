package dev.nickolaj.pocketnix.terminal.ghostty

import kotlin.math.abs

/**
 * What the touch on a [GhosttyView] may still do, from its first finger down to its last one up. One that stops a fling
 * is neither a tap nor a click, and one that pinched doesn't scroll, also not with the finger left after the pinch.
 */
internal class TerminalTouch(
    /** A second tap this soon after one isn't another: it would open a link twice. */
    private val doubleTapMs: Long
) {
    private var remainder = 0f
    private var scrolled = false
    private var pinched = false
    private var longPressed = false
    private var stoppedFling = false
    private var tappedAt: Long? = null

    /** The first finger is down, on a fling with [flingRowsLeft] to go, 0 without one. */
    fun down(flingRowsLeft: Int) {
        remainder = 0f
        scrolled = false
        pinched = false
        longPressed = false
        // On its last row it looks still, so nobody means to stop it.
        stoppedFling = abs(flingRowsLeft) > 1
    }

    fun pinched() {
        pinched = true
    }

    fun longPressed() {
        longPressed = true
    }

    /** The rows a move of [distance] pixels scrolls; the pixels short of a row count for the next. */
    fun drag(distance: Float, lineSpacing: Int): Int {
        if (pinched) return 0
        scrolled = true
        val whole = distance + remainder
        val rows = dragRows(whole, lineSpacing)
        remainder = whole - rows * lineSpacing
        return rows
    }

    /** Whether its last speed may become a fling. */
    val flings: Boolean get() = !pinched

    /** Whether it is a click for a program that reads the mouse. */
    val clicks: Boolean get() = !scrolled && !pinched && !longPressed && !stoppedFling

    /** Whether the tap it ended in at [ms] counts. */
    fun taps(ms: Long): Boolean {
        val last = tappedAt
        if (stoppedFling || (last != null && ms - last < doubleTapMs)) return false
        tappedAt = ms
        return true
    }
}

/**
 * The rows a fling may go from a view whose [GhosttyGrid.topRow] and [GhosttyGrid.scrollOffset] these are: up to the
 * oldest one, and down without an end, as output moves the bottom on meanwhile.
 */
internal fun flingRange(topRow: Int, scrollOffset: Int): IntRange = -scrollOffset..(if (topRow == 0) 0 else Int.MAX_VALUE)
