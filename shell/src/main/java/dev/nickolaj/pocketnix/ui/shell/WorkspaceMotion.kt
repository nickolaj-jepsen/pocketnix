package dev.nickolaj.pocketnix.ui.shell

import dev.nickolaj.pocketnix.core.WorkspaceSummary

/** The hosts the overview stacks: those that are connected and the one with the focus. One that's only configured changes nothing. */
internal fun List<WorkspaceSummary>.stacked(): List<WorkspaceSummary> = filter { it.connected || it.focused }

/**
 * Pure gesture math for Niri-style vertical workspace switching in the overview.
 *
 * Dragging down (positive [dy]) pulls the previous workspace (index - 1) down into view;
 * dragging up (negative [dy]) pulls the next workspace (index + 1) up into view.
 */
internal object WorkspaceMotion {
    /** How far a finger drags vertically to commit a workspace switch, in dp. */
    const val SWITCH_DP = 56f

    /** Hysteresis ratio when pulling back before releasing. */
    const val BACK_RATIO = 0.75f

    /** Resistance applied when dragging past the first or last workspace. */
    const val EDGE_RESISTANCE = 0.25f

    /** Vertical velocity (dp/s) that commits a workspace switch on release. */
    const val FLICK_DP = 450f

    /** Applies edge resistance when dragging past [index] = 0 or [count] - 1. */
    fun offset(dy: Float, index: Int, count: Int): Float {
        if (count <= 1) return 0f
        val pastTop = dy > 0f && index <= 0
        val pastBottom = dy < 0f && index >= count - 1
        return if (pastTop || pastBottom) dy * EDGE_RESISTANCE else dy
    }

    /**
     * Direction the drag currently leans toward: -1 for previous (drag down), +1 for next (drag up), or 0.
     * Uses hysteresis relative to [previous] so resting near the threshold doesn't jitter haptics.
     */
    fun leaning(dy: Float, index: Int, count: Int, density: Float, previous: Int): Int {
        if (count <= 1) return 0
        val threshold = SWITCH_DP * density
        val back = threshold * BACK_RATIO
        return when {
            dy > 0f && index > 0 -> if (dy >= if (previous == -1) back else threshold) -1 else 0
            dy < 0f && index < count - 1 -> if (-dy >= if (previous == 1) back else threshold) 1 else 0
            else -> 0
        }
    }

    /**
     * Target workspace index on release from [index] after dragging [dy] px and releasing at [vy] px/s.
     * Returns [index] if the gesture stays on the current workspace.
     */
    fun target(dy: Float, vy: Float, index: Int, count: Int, density: Float): Int {
        if (count <= 1) return index.coerceIn(0, (count - 1).coerceAtLeast(0))
        val flick = FLICK_DP * density
        val threshold = SWITCH_DP * density
        val step = when {
            vy >= flick && index > 0 -> -1
            vy <= -flick && index < count - 1 -> 1
            dy >= threshold && vy > -flick && index > 0 -> -1
            dy <= -threshold && vy < flick && index < count - 1 -> 1
            else -> 0
        }
        return (index + step).coerceIn(0, count - 1)
    }
}
