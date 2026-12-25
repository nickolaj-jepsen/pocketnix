package dev.nickolaj.pocketnix.core

import android.view.KeyCharacterMap
import android.view.KeyEvent

/**
 * Picks the keys of a hardware keyboard that are to skip Android's input method: Ctrl, Alt and Meta, and what's pressed with
 * them. An input method can keep those, or hand them back late as a virtual keyboard's, as Gboard does with the keys that wake
 * it. The other keys go through it, as it may compose text of them. Asked in one Android window's `dispatchKeyEventPreIme`.
 */
class KeysBeforeIme {
    private val taken = HashSet<Int>()

    /** Whether [e] is to skip it. A key's repeats and release go the way of its press, and none is picked anew without [may]. */
    fun takes(e: KeyEvent, may: Boolean): Boolean {
        if (e.isSystem || e.deviceId == KeyCharacterMap.VIRTUAL_KEYBOARD) return false
        return takes(e.keyCode, e.action == KeyEvent.ACTION_DOWN, e.repeatCount > 0, e.metaState, may) { e.unicodeChar != 0 }
    }

    /** As above, with the event as its parts; [types] is whether it types a character. */
    internal fun takes(code: Int, down: Boolean, repeat: Boolean, metaState: Int, may: Boolean, types: () -> Boolean): Boolean {
        if (!down) return taken.remove(code)
        if (repeat) return code in taken
        val takes = may && (code in MODIFIERS || combined(metaState, types))
        if (takes) taken += code else taken -= code
        return takes
    }

    private fun combined(metaState: Int, types: () -> Boolean): Boolean = when (metaState and HELD) {
        0 -> false

        // AltGr, which many layouts have characters under.
        KeyEvent.META_ALT_ON or KeyEvent.META_ALT_RIGHT_ON -> !types()

        else -> true
    }

    private companion object {
        /** Not Shift, by which an input method may change its language. */
        val MODIFIERS = setOf(
            KeyEvent.KEYCODE_CTRL_LEFT,
            KeyEvent.KEYCODE_CTRL_RIGHT,
            KeyEvent.KEYCODE_ALT_LEFT,
            KeyEvent.KEYCODE_ALT_RIGHT,
            KeyEvent.KEYCODE_META_LEFT,
            KeyEvent.KEYCODE_META_RIGHT
        )
        const val HELD = KeyEvent.META_CTRL_MASK or KeyEvent.META_ALT_MASK or KeyEvent.META_META_MASK
    }
}
