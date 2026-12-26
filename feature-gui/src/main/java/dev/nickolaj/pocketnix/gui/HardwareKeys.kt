package dev.nickolaj.pocketnix.gui

import android.view.KeyEvent

/**
 * A hardware keyboard's key events for [window] as KEY and MODIFIERS frames
 * (docs/gui-protocol.md, Input). Takes an event's parts, as a JVM test has no
 * KeyEvent to give.
 *
 * An input method can keep a press and hand it back after the key's own
 * release has gone by, or AltGr's, which skips the input method
 * ([dev.nickolaj.pocketnix.core.KeysBeforeIme]).
 */
internal class HardwareKeys(private val window: Int, private val guest: GuestModifiers) {
    /** The down time of each key's last release, by evdev code. */
    private val released = HashMap<Int, Long>()

    /** AltGr is down in the guest. */
    private var altGr = false

    /**
     * The frames for a key event, in order: none for a repeat, null for a key the guest has no code for. [downTime] is the
     * event's, which a press shares with its release.
     */
    fun key(keyCode: Int, scanCode: Int, down: Boolean, metaState: Int, downTime: Long, repeat: Boolean = false, cancelled: Boolean = false): List<ByteArray>? {
        val code = EvdevKeys.code(keyCode, scanCode, virtual = false)
        if (code == 0) return null
        // Clients repeat keys themselves.
        if (repeat) return emptyList()
        if (keyCode == KeyEvent.KEYCODE_ALT_RIGHT) altGr = down
        val needsAltGr = needsAltGr(metaState)
        val mods = mods(metaState)
        if (!down) {
            released[code] = downTime
            return release(keyCode, code, mods, cancelled)
        }
        val held = guest.of(window)
        val press = press(keyCode, code, mods, needsAltGr)
        // With its release gone by, nothing else would let go of the key.
        return if (released[code] == downTime) press + release(keyCode, code, held) else press
    }

    /** The MOD_* bits for [metaState]. Told of Alt without AltGr's key, the guest would take its character, or a click, for Alt's. */
    fun mods(metaState: Int): Int = EvdevKeys.mods(if (needsAltGr(metaState)) metaState and KeyEvent.META_ALT_MASK.inv() else metaState)

    /** AltGr alone is held, and its key is up in the guest. */
    private fun needsAltGr(metaState: Int) = !altGr && metaState and KeyEvent.META_ALT_MASK == KeyEvent.META_ALT_ON or KeyEvent.META_ALT_RIGHT_ON

    private fun press(keyCode: Int, code: Int, mods: Int, needsAltGr: Boolean): List<ByteArray> {
        val key = Gui.key(window, code, true)
        return when {
            // The guest turns a lock on at the press, Android at the release: told of the press's state, it'd turn it off again.
            EvdevKeys.isLock(keyCode) -> listOf(key)

            EvdevKeys.isModifier(keyCode) -> listOfNotNull(key, guest.tellChanged(window, mods))

            // The press may be the first the window hears of a modifier held or a lock turned elsewhere. Never say it twice:
            // where the guest's layout has Ctrl on Caps Lock's key, MODIFIERS lets go of it.
            else -> listOfNotNull(guest.tellChanged(window, mods)) + if (needsAltGr) listOf(Gui.key(window, ALT_GR, true), key, Gui.key(window, ALT_GR, false)) else listOf(key)
        }
    }

    private fun release(keyCode: Int, code: Int, mods: Int, cancelled: Boolean = false): List<ByteArray> {
        val key = Gui.key(window, code, false)
        return when {
            // Android made it up, with the meta state of the press: a modifier's still has itself held.
            cancelled -> listOf(key).also { guest.unsure() }

            // Told even when it was before: the press turned the guest's from that.
            EvdevKeys.isLock(keyCode) -> listOf(key, guest.tell(window, mods))

            else -> listOfNotNull(key, guest.tellChanged(window, mods))
        }
    }

    private companion object {
        val ALT_GR = EvdevKeys.code(KeyEvent.KEYCODE_ALT_RIGHT, 0, virtual = false)
    }
}
