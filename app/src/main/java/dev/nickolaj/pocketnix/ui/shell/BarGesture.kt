package dev.nickolaj.pocketnix.ui.shell

import kotlin.math.abs
import kotlin.math.hypot

/** What a touch on the bar asks for. */
sealed interface BarAction {
    data object None : BarAction

    /** The strip is grabbed; the drags that follow count from here. */
    data object Grab : BarAction

    /** The finger is [dx] pixels from where it was at [Grab]. */
    data class Drag(val dx: Float) : BarAction

    /** The strip is let go, at the finger's speed. */
    data object Release : BarAction

    /** The touch was taken away in a drag. */
    data object Cancel : BarAction

    data object Overview : BarAction

    /** A swipe down, which puts away what is open. */
    data object Down : BarAction

    data object Tap : BarAction

    /** A second tap near the first. The first was a [Tap] of its own. */
    data object DoubleTap : BarAction
}

/** Reads the touches on the bar, one at a time. Pixels, and milliseconds of one clock. */
class BarGesture(private val density: Float) {
    private enum class State { IDLE, DOWN, DRAGGING, DONE }

    private var state = State.IDLE
    private var downX = 0f
    private var downY = 0f

    // The finger has been further from where it came down than a tap's may.
    private var strayed = false
    private var tapX = 0f
    private var tapAt: Long? = null

    fun down(x: Float, y: Float) {
        state = State.DOWN
        strayed = false
        downX = x
        downY = y
    }

    fun move(x: Float, y: Float): BarAction {
        val dx = x - downX
        val dy = y - downY
        val slop = SLOP_DP * density
        if (hypot(dx, dy) > slop) strayed = true
        return when {
            state == State.DRAGGING -> BarAction.Drag(dx)

            state != State.DOWN || hypot(dx, dy) <= slop -> BarAction.None

            abs(dx) >= abs(dy) -> {
                state = State.DRAGGING
                downX = x
                BarAction.Grab
            }

            dy > SWIPE_DOWN_DP * density -> {
                state = State.DONE
                BarAction.Down
            }

            -dy > SWIPE_UP_DP * density -> {
                state = State.DONE
                BarAction.Overview
            }

            else -> BarAction.None
        }
    }

    fun up(x: Float, now: Long): BarAction {
        val was = state
        state = State.IDLE
        val first = tapAt
        tapAt = null
        return when {
            was == State.DRAGGING -> BarAction.Release

            was != State.DOWN || strayed || abs(x - downX) > SLOP_DP * density -> BarAction.None

            first != null && now - first <= DOUBLE_TAP_MS && abs(x - tapX) <= DOUBLE_TAP_SLOP_DP * density -> BarAction.DoubleTap

            else -> {
                tapAt = now
                tapX = x
                BarAction.Tap
            }
        }
    }

    fun cancel(): BarAction {
        val was = state
        state = State.IDLE
        tapAt = null
        return if (was == State.DRAGGING) BarAction.Cancel else BarAction.None
    }

    companion object {
        const val SLOP_DP = 10
        const val SWIPE_UP_DP = 24
        const val SWIPE_DOWN_DP = 24
        const val DOUBLE_TAP_MS = 300L
        const val DOUBLE_TAP_SLOP_DP = 48
    }
}
