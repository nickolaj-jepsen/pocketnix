package dev.nickolaj.pocketnix.ui.shell

import kotlin.math.abs
import kotlin.math.hypot

/** What a touch on the bar asks for. */
sealed interface BarAction {
    data object None : BarAction

    /** The strip is grabbed; the drags that follow count from here. */
    data object Grab : BarAction

    /** The finger is [dx] pixels from where it was at [Grab], and [up] pixels over it. Let go of slowly now, it's a swipe [down]. */
    data class Drag(val dx: Float, val up: Float, val down: Boolean = false) : BarAction

    /** The strip is let go at these speeds, in pixels a second. [down] for a swipe down, which puts away what is open. */
    data class Release(val vx: Float, val up: Float, val down: Boolean) : BarAction

    /** The strip is let go, at no speed: a second finger came. */
    data object Settle : BarAction

    /** The touch was taken away in a drag. */
    data object Cancel : BarAction

    data object Tap : BarAction
}

/** Reads the touches on the bar, one at a time. In pixels. */
class BarGesture(private val density: Float) {
    private enum class State { IDLE, DOWN, DRAGGING }

    private val drag = StripDrag(density)
    private val pull = Pull(density)
    private var state = State.IDLE
    private var downX = 0f
    private var downY = 0f

    // Far enough down for a swipe down.
    private var low = false

    fun down(x: Float, y: Float) {
        state = State.DOWN
        downX = x
        downY = y
    }

    /** [onKey]: it began on a key, whose tap may wobble further than one on the bar itself. */
    fun move(x: Float, y: Float, onKey: Boolean = false): BarAction {
        val dx = x - downX
        val dy = y - downY
        return when {
            state == State.DRAGGING -> {
                follow(y)
                BarAction.Drag(drag.along(x), drag.up(y), low)
            }

            state != State.DOWN || hypot(dx, dy) <= (if (onKey) KEY_SLOP_DP else SLOP_DP) * density -> BarAction.None

            else -> {
                state = State.DRAGGING
                // A swipe down is as long from a key as from beside it: the keys stand low on the screen.
                val further = if (onKey && dy > 0) (KEY_SLOP_DP - SLOP_DP) * density else 0f
                drag.begin(x, y - further, sideways = abs(dx) >= abs(dy))
                pull.begin(-dy)
                low = false
                BarAction.Grab
            }
        }
    }

    /** The finger is up, at [vx] and [vy] pixels a second. */
    fun up(x: Float, y: Float, vx: Float = 0f, vy: Float = 0f): BarAction {
        val was = state
        state = State.IDLE
        return when {
            was == State.DRAGGING -> BarAction.Release(vx, drag.upSpeed(y, vy), down = isDown(y, vx, vy))
            was != State.DOWN || hypot(x - downX, y - downY) > SLOP_DP * density -> BarAction.None
            else -> BarAction.Tap
        }
    }

    private fun follow(y: Float) {
        val up = drag.up(y)
        pull.to(up)
        low = !drag.sideways && up < -(if (low) SWIPE_BACK_DP else SWIPE_DOWN_DP) * density
    }

    private fun isDown(y: Float, vx: Float, vy: Float): Boolean {
        follow(y)
        val on = StripMotion.carry(vy, vx, density)
        return when {
            drag.sideways -> false

            on == 0f -> low

            // Never against the flick, however far the finger had gone.
            else -> on > 0 && pull.end(0f - vy, vx) < -SWIPE_DOWN_DP * density
        }
    }

    fun secondFinger(): BarAction = end(BarAction.Settle)

    /** A key needs the rest of the touch. */
    fun taken(): BarAction = end(BarAction.Settle)

    fun cancel(): BarAction = end(BarAction.Cancel)

    private fun end(ofDrag: BarAction): BarAction {
        val was = state
        state = State.IDLE
        return if (was == State.DRAGGING) ofDrag else BarAction.None
    }

    companion object {
        const val SLOP_DP = 10
        const val KEY_SLOP_DP = 18
        const val SWIPE_DOWN_DP = 24

        /** How far down a finger that was past [SWIPE_DOWN_DP] still means it, in dp: less, or one that rests there would change its mind over and over. */
        const val SWIPE_BACK_DP = 18

        /** How far a finger on the bar goes down to take the pages out of the overview, in dp: there's little screen under it. */
        const val WAY_DOWN_DP = 72
    }
}
