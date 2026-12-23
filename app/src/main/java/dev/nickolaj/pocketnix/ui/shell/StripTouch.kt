package dev.nickolaj.pocketnix.ui.shell

import kotlin.math.abs
import kotlin.math.hypot

/** What a touch on the strip asks for. */
sealed interface StripAction {
    data object None : StripAction

    /** The strip is grabbed; the drags that follow count from here. */
    data object Grab : StripAction

    /** The finger is [dx] pixels from where it was at [Grab]. */
    data class Drag(val dx: Float) : StripAction

    /** The strip is let go, at the finger's speed. */
    data object Release : StripAction

    /** The strip is let go, at no speed: a second finger came. */
    data object Settle : StripAction

    /** The touch was taken away in a drag. */
    data object Cancel : StripAction

    /** The overview's page at a point is [dy] pixels, never below 0, from its place. */
    data class Lift(val x: Float, val y: Float, val dy: Float) : StripAction

    /** The lifted page is let go; [close] when it was far enough up to be closed. */
    data class Drop(val close: Boolean) : StripAction

    /** A tap in the overview. */
    data class Tap(val x: Float, val y: Float) : StripAction
}

/** Reads the touches on the strip, one at a time, in pixels. */
class StripTouch(private val density: Float) {
    private enum class State { PAGE, DRAG, CARD, LIFT, SPENT }

    private val edge = EdgeGesture(density)
    private var state = State.SPENT
    private var downX = 0f
    private var downY = 0f

    /** The strip has the touch, and no page is to get it. */
    val taken: Boolean get() = state != State.PAGE

    /** A page has the touch, but the strip may yet take it. */
    val waiting: Boolean get() = state == State.PAGE && edge.waiting

    /** A touch began on a strip [width] wide. [moving] is a strip that flies, which the finger catches. For [finger] and [edges] see [EdgeGesture.down]. */
    fun down(x: Float, y: Float, width: Float, finger: Boolean, edges: Boolean, moving: Boolean, overview: Boolean): StripAction {
        downX = x
        downY = y
        edge.stop()
        state = when {
            moving -> State.DRAG
            overview -> State.CARD
            else -> State.PAGE
        }
        if (state == State.PAGE) edge.down(x, y, width, finger, edges)
        return if (moving) StripAction.Grab else StripAction.None
    }

    fun move(x: Float, y: Float): StripAction {
        val dx = x - downX
        val dy = y - downY
        return when (state) {
            State.PAGE -> if (edge.move(x, y)) grab(x) else StripAction.None

            State.DRAG -> StripAction.Drag(dx)

            State.LIFT -> StripAction.Lift(downX, downY, dy.coerceAtMost(0f))

            State.CARD -> when {
                hypot(dx, dy) <= SLOP_DP * density -> StripAction.None

                abs(dx) >= abs(dy) -> grab(x)

                dy < 0 -> {
                    state = State.LIFT
                    StripAction.Lift(downX, downY, dy)
                }

                else -> {
                    state = State.SPENT
                    StripAction.None
                }
            }

            State.SPENT -> StripAction.None
        }
    }

    private fun grab(x: Float): StripAction {
        state = State.DRAG
        downX = x
        return StripAction.Grab
    }

    /** A second finger came: a page keeps the touch, and the strip is done with it. */
    fun secondFinger(): StripAction {
        edge.stop()
        val was = state
        if (was != State.PAGE) state = State.SPENT
        return when (was) {
            State.DRAG -> StripAction.Settle
            State.LIFT -> StripAction.Drop(close = false)
            else -> StripAction.None
        }
    }

    /** The finger is up. A page lifted by more than [closeAt] is to be closed. */
    fun up(y: Float, closeAt: Float): StripAction = end { was ->
        when (was) {
            State.DRAG -> StripAction.Release
            State.LIFT -> StripAction.Drop(close = downY - y > closeAt)
            State.CARD -> StripAction.Tap(downX, downY)
            else -> StripAction.None
        }
    }

    fun cancel(): StripAction = end { was ->
        when (was) {
            State.DRAG -> StripAction.Cancel
            State.LIFT -> StripAction.Drop(close = false)
            else -> StripAction.None
        }
    }

    private fun end(action: (State) -> StripAction): StripAction {
        val was = state
        state = State.SPENT
        edge.stop()
        return action(was)
    }

    companion object {
        const val SLOP_DP = 10
    }
}
