package dev.nickolaj.pocketnix.ui.shell

import android.view.KeyEvent

/** With these a key is the shell's. */
internal val SHELL_MODIFIERS = setOf(Modifier.CTRL, Modifier.ALT)

/** The modifiers in a key event's [metaState]. */
internal fun modifiersOf(metaState: Int): Set<Modifier> = Modifier.entries.filterTo(HashSet()) { metaState and it.mask != 0 }

private val Modifier.mask: Int
    get() = when (this) {
        Modifier.CTRL -> KeyEvent.META_CTRL_MASK
        Modifier.ALT -> KeyEvent.META_ALT_MASK
        Modifier.SHIFT -> KeyEvent.META_SHIFT_MASK
        Modifier.META -> KeyEvent.META_META_MASK
    }

/** The release of a key, with the state after it. */
internal data class KeyUp(val code: Int, val scanCode: Int, val metaState: Int) {
    /** Its event, at the time and from the keyboard of [e]. */
    fun of(e: KeyEvent) = KeyEvent(e.downTime, e.eventTime, KeyEvent.ACTION_UP, code, 0, metaState, e.deviceId, scanCode, 0, e.source)
}

/** The modifier keys that the focused page saw go down, by the scan codes it knows them by. */
internal class HeldKeys {
    private val held = LinkedHashMap<Int, Int>()

    /** The page got key [code]. */
    fun passed(code: Int, scanCode: Int, down: Boolean) {
        if (code !in KEYS) return
        if (down) held[code] = scanCode else held -= code
    }

    /** Lets go of the held keys for [modifiers]: the releases the page is to get, for keys that are still down with [metaState]. */
    fun release(modifiers: Set<Modifier>, metaState: Int): List<KeyUp> {
        var state = metaState
        val keys = held.filterKeys { KEYS[it] in modifiers }
        held -= keys.keys
        return keys.map { (code, scanCode) ->
            KEYS[code]?.let { state = state and it.mask.inv() }
            KeyUp(code, scanCode, state)
        }
    }

    private companion object {
        val KEYS = mapOf(
            KeyEvent.KEYCODE_CTRL_LEFT to Modifier.CTRL,
            KeyEvent.KEYCODE_CTRL_RIGHT to Modifier.CTRL,
            KeyEvent.KEYCODE_ALT_LEFT to Modifier.ALT,
            KeyEvent.KEYCODE_ALT_RIGHT to Modifier.ALT,
            KeyEvent.KEYCODE_SHIFT_LEFT to Modifier.SHIFT,
            KeyEvent.KEYCODE_SHIFT_RIGHT to Modifier.SHIFT,
            KeyEvent.KEYCODE_META_LEFT to Modifier.META,
            KeyEvent.KEYCODE_META_RIGHT to Modifier.META
        )
    }
}
