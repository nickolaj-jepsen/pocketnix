package dev.nickolaj.pocketnix.gui

/**
 * A hardware keyboard's key events for [window] as KEY and MODIFIERS frames
 * (docs/gui-protocol.md, Input). Takes an event's parts, as a JVM test has no
 * KeyEvent to give.
 */
internal class HardwareKeys(private val window: Int, private val guest: GuestModifiers) {
    /** The frames for a key event, in order: none for a repeat, null for a key the guest has no code for. */
    fun key(keyCode: Int, scanCode: Int, down: Boolean, metaState: Int, repeat: Boolean = false, cancelled: Boolean = false): List<ByteArray>? {
        val code = EvdevKeys.code(keyCode, scanCode, virtual = false)
        if (code == 0) return null
        // Clients repeat keys themselves.
        if (repeat) return emptyList()
        val key = Gui.key(window, code, down)
        val mods = EvdevKeys.mods(metaState)
        return when {
            // Android made it up, with the meta state of the press: a modifier's still has itself held.
            cancelled -> listOf(key).also { guest.unsure() }

            // The guest turns a lock on at the press, Android at the release: told of the press's state, it'd turn it off again.
            down && EvdevKeys.isLock(keyCode) -> listOf(key).also { guest.unsure() }

            // The press may be the first the window hears of a modifier held or a lock turned elsewhere.
            down && !EvdevKeys.isModifier(keyCode) -> listOf(guest.tell(window, mods), key)

            else -> listOfNotNull(key, guest.tellChanged(window, mods))
        }
    }
}
