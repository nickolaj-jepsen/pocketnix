package dev.nickolaj.pocketnix.ui.shell

import kotlin.math.abs
import kotlin.math.hypot

/** What a touch on the strip asks for. */
sealed interface StripAction {
    data object None : StripAction

    /** The strip is grabbed; the drags that follow count from here. */
    data object Grab : StripAction

    /** The finger is [dx] pixels from where it was at [Grab], and [up] pixels over it, which is never more than 0. */
    data class Drag(val dx: Float, val up: Float = 0f) : StripAction

    /** The strip is let go at these speeds, in pixels a second. */
    data class Release(val vx: Float, val up: Float = 0f) : StripAction

    /** The strip is let go, at no speed: a second finger came. */
    data object Settle : StripAction

    /** The touch was taken away in a drag. */
    data object Cancel : StripAction

    /** The overview's page at a point is [dy] pixels, never more than 0, from its place; let go of slowly now, it's to be closed when it's [far] enough. Lets go of a strip that was grabbed. */
    data class Lift(val x: Float, val y: Float, val dy: Float, val far: Boolean = false) : StripAction

    /** The lifted page is let go; [close] when it was far enough up to be closed. */
    data class Drop(val close: Boolean) : StripAction

    /** A tap in the overview. Lets go of a strip that was grabbed. */
    data class Tap(val x: Float, val y: Float) : StripAction

    /** Vertical workspace drag in the overview: [dy] px from touch down (positive = down = previous host). */
    data class WorkspaceDrag(val dy: Float) : StripAction

    /** Vertical workspace drag ended at [dy] px and [vy] px/s. */
    data class WorkspaceRelease(val dy: Float, val vy: Float) : StripAction

    /** Vertical workspace drag cancelled or interrupted by a second finger. */
    data object WorkspaceCancel : StripAction
}

/** Reads the touches on the strip, one at a time, in pixels. */
class StripTouch(private val density: Float) {
    private enum class State { PAGE, DRAG, CARD, LIFT, WORKSPACE, SPENT }

    private val edge = EdgeGesture(density)
    private val drag = StripDrag(density)

    // The drag began on a page of the overview, where going down closes it.
    private var closes = false
    private var verticalWorkspaces = false
    private var state = State.SPENT
    private var downX = 0f
    private var downY = 0f

    // The touch caught a flying strip in the overview, and may yet be any gesture there.
    private var caught = false

    // It has been further from where it began than a tap's may.
    private var strayed = false

    // The lifted page is high enough to be closed.
    private var far = false

    /** How far up a page of the overview is to be closed, in pixels. */
    var closeAt = Float.MAX_VALUE

    /** The strip has the touch, and no page is to get it. */
    val taken: Boolean get() = state != State.PAGE

    /** A page has the touch, but the strip may yet take it. */
    val waiting: Boolean get() = state == State.PAGE && edge.waiting

    /** A touch began on a strip [width] wide. [moving] is a strip that flies, which the finger catches. For [finger] and [edges] see [EdgeGesture.down]. With [verticalWorkspaces], going up or down in the overview is for the hosts and not for a page. */
    fun down(x: Float, y: Float, width: Float, finger: Boolean, edges: Boolean, moving: Boolean, overview: Boolean, verticalWorkspaces: Boolean = false): StripAction {
        downX = x
        downY = y
        edge.stop()
        caught = moving && overview
        strayed = false
        far = false
        this.verticalWorkspaces = overview && verticalWorkspaces
        state = when {
            overview -> State.CARD
            moving -> State.DRAG
            else -> State.PAGE
        }
        closes = overview && !this.verticalWorkspaces
        drag.begin(x, y, sideways = true)
        if (state == State.PAGE) edge.down(x, y, width, finger, edges)
        return if (moving) StripAction.Grab else StripAction.None
    }

    fun move(x: Float, y: Float): StripAction {
        val dx = x - downX
        val dy = y - downY
        if (hypot(dx, dy) > SLOP_DP * density) strayed = true
        return when (state) {
            State.PAGE -> if (edge.move(x, y)) grab(x, y, sideways = true) else StripAction.None

            // Up is for a page that is lifted.
            State.DRAG -> StripAction.Drag(drag.along(x), if (closes) drag.up(y).coerceAtMost(0f) else 0f)

            State.LIFT -> lift(y)

            State.WORKSPACE -> StripAction.WorkspaceDrag(dy)

            State.CARD -> when {
                hypot(dx, dy) <= SLOP_DP * density -> StripAction.None

                verticalWorkspaces && abs(dy) > abs(dx) -> {
                    state = State.WORKSPACE
                    StripAction.WorkspaceDrag(dy)
                }

                verticalWorkspaces -> grab(x, y, sideways = true)

                -dy > abs(dx) -> {
                    state = State.LIFT
                    lift(y)
                }

                else -> grab(x, y, sideways = abs(dx) >= dy)
            }

            State.SPENT -> StripAction.None
        }
    }

    private fun lift(y: Float): StripAction {
        val up = (downY - y).coerceAtLeast(0f)
        // Lower on the way back, or a finger that rests there would change its mind over and over.
        far = up > if (far) closeAt * StripMotion.TURN_BACK / StripMotion.TURN else closeAt
        return StripAction.Lift(downX, downY, 0f - up, far)
    }

    private fun grab(x: Float, y: Float, sideways: Boolean): StripAction {
        state = State.DRAG
        drag.begin(x, y, sideways)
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
            State.WORKSPACE -> StripAction.WorkspaceCancel
            State.CARD -> if (caught) StripAction.Settle else StripAction.None
            else -> StripAction.None
        }
    }

    /** The finger is up, at [vx] and [vy] pixels a second. A page flicked up is to be closed, and one that is far enough up and isn't flicked back. */
    fun up(y: Float, vx: Float, vy: Float): StripAction = end { was ->
        val flick = FLICK_DP * density
        when (was) {
            State.DRAG -> StripAction.Release(vx, if (closes && drag.up(y) <= 0) drag.upSpeed(y, vy) else 0f)

            State.LIFT -> {
                lift(y)
                StripAction.Drop(close = y < downY && (vy < -flick || (vy <= flick && far)))
            }

            State.WORKSPACE -> StripAction.WorkspaceRelease(y - downY, vy)

            State.CARD -> if (!strayed) {
                StripAction.Tap(downX, downY)
            } else if (caught) {
                StripAction.Settle
            } else {
                StripAction.None
            }

            else -> StripAction.None
        }
    }

    fun cancel(): StripAction = end { was ->
        when (was) {
            State.DRAG -> StripAction.Cancel
            State.LIFT -> StripAction.Drop(close = false)
            State.WORKSPACE -> StripAction.WorkspaceCancel
            State.CARD -> if (caught) StripAction.Cancel else StripAction.None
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

        /** How fast a page is thrown out of the overview, in dp a second. */
        const val FLICK_DP = 500
    }
}
