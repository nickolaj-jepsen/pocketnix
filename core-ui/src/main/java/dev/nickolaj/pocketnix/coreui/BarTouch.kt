package dev.nickolaj.pocketnix.coreui

import android.view.KeyEvent
import dev.nickolaj.pocketnix.agent.ExtraKey
import kotlin.math.abs
import kotlin.math.hypot

/**
 * The touch on a bar that moves things when it's swiped and has keys on it. The bar takes a touch that goes anywhere, from
 * its keys too, until the key needs the rest of it. [ready] says whether the keys take touches at all now.
 */
class BarTouch(val ready: () -> Boolean) {
    private var needed: (() -> Boolean)? = null

    /** It began on a key, so it may wobble further before it's a swipe. */
    val onKey: Boolean get() = needed != null

    /** The key needs the rest of it: it's no swipe any more. */
    val taken: Boolean get() = needed?.invoke() == true

    /** The touch that just began is on a key, which needs it from when [needed] says so. */
    fun began(needed: () -> Boolean) {
        this.needed = needed
    }

    /** A new touch begins, on whatever it's on. */
    fun begins() {
        needed = null
    }
}

/** What a key of the bar does while a finger rests on it. */
internal sealed interface Rest {
    /** Nothing: the key goes out once, as the finger lifts. */
    data object Waits : Rest

    data object Repeats : Rest

    /** [key] goes out once in the key's place, with Shift if [shifted]. */
    data class Sends(val key: String, val shifted: Boolean = false) : Rest

    /** The modifier is on for the keys typed meanwhile. */
    data class Holds(val modifier: Modifier) : Rest
}

internal fun rest(key: ExtraKey): Rest {
    val action = ExtraKeys.action(key.key)
    val popup = key.popup
    return when {
        action is KeyAction.Toggle -> Rest.Holds(action.modifier)

        popup != null -> Rest.Sends(popup)

        action is KeyAction.Code -> when (action.keyCode) {
            KeyEvent.KEYCODE_TAB -> Rest.Sends("TAB", shifted = true)

            // Each repeat would be a press of its own: an Enter held at the end of a tab would close it, and start it again.
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_ESCAPE -> Rest.Waits

            else -> Rest.Repeats
        }

        else -> Rest.Repeats
    }
}

/**
 * Which arrow a finger that went [dx] and [dy] from where it came down on the arrows key points at; null within [least] of
 * there. It keeps to the one it points at [now] for a bit longer: every change types an arrow, and a finger isn't still.
 */
internal fun arrowTowards(dx: Float, dy: Float, least: Float, now: String? = null): String? {
    val x = abs(dx) * if (now == "LEFT" || now == "RIGHT") ARROW_KEEPS else 1f
    val y = abs(dy) * if (now == "UP" || now == "DOWN") ARROW_KEEPS else 1f
    return when {
        hypot(dx, dy) < (if (now == null) least else least / ARROW_KEEPS) -> null
        x > y -> if (dx > 0) "RIGHT" else "LEFT"
        else -> if (dy > 0) "DOWN" else "UP"
    }
}

private const val ARROW_KEEPS = 1.4f
