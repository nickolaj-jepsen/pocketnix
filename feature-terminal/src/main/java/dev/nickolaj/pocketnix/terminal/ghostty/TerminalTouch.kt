package dev.nickolaj.pocketnix.terminal.ghostty

import kotlin.math.abs

/**
 * What the touch on a [GhosttyView] may still do, from its first finger down to its last one up. One that stops a fling
 * is neither a tap nor a click, and one that pinched doesn't scroll, also not with the finger left after the pinch. One
 * that began on rows scrolled back to is the view's throughout: a program that reads the mouse doesn't get what is left
 * of it at the bottom.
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
    private var scrolledBack = false
    private var tappedAt: Long? = null

    /** The first finger is down, on a fling with [flingRowsLeft] to go, 0 without one, and on a view [scrolledBack] or at its bottom. */
    fun down(flingRowsLeft: Int, scrolledBack: Boolean) {
        this.scrolledBack = scrolledBack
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

    /** Whether its scroll is for a program that reads the mouse. */
    val reachesProgram: Boolean get() = !scrolledBack

    /** Whether it is a click for a program that reads the mouse. */
    val clicks: Boolean get() = reachesProgram && !scrolled && !pinched && !longPressed && !stoppedFling

    /** Whether the tap it ended in at [ms] counts. */
    fun taps(ms: Long): Boolean {
        val last = tappedAt
        if (stoppedFling || (last != null && ms - last < doubleTapMs)) return false
        tappedAt = ms
        return true
    }
}

/**
 * Whether a program that reads the mouse ([mouseTracking]) gets it, from a view whose [GhosttyGrid.topRow] this is: rows
 * scrolled back to aren't on its screen, so a click there would hit something else, and a scroll that went to it would
 * leave no way back to the bottom.
 */
internal fun programGetsMouse(mouseTracking: Boolean, topRow: Int): Boolean = mouseTracking && topRow == 0

/**
 * The rows a fling may go from a view whose [GhosttyGrid.topRow] and [GhosttyGrid.scrollOffset] these are: up to the
 * oldest one, and down without an end, as output moves the bottom on meanwhile.
 */
internal fun flingRange(topRow: Int, scrollOffset: Int): IntRange = -scrollOffset..(if (topRow == 0) 0 else Int.MAX_VALUE)

/**
 * The middle, in pixels, of cell [index] of [count] that are [size] wide or high, or of the nearest one. Beside the last
 * whole cell there is a strip too narrow for another, where the encoder would drop a press but not its release.
 */
internal fun cellMiddle(index: Int, count: Int, size: Int): Float = (index.coerceIn(0, maxOf(0, count - 1)) + 0.5f) * size
