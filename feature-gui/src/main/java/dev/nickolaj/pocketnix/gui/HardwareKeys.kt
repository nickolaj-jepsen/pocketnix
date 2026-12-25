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
            // The release tells even what was told before: the press turned the guest's from that.
            EvdevKeys.isLock(keyCode) -> if (down) listOf(key) else listOf(key, guest.tell(window, mods))

            // The press may be the first the window hears of a modifier held or a lock turned elsewhere. Never say it twice:
            // where the guest's layout has Ctrl or BackSpace on Caps Lock's key, MODIFIERS lets go of it or types it.
            down && !EvdevKeys.isModifier(keyCode) -> listOfNotNull(guest.tellChanged(window, mods), key)

            else -> listOfNotNull(key, guest.tellChanged(window, mods))
        }
    }
}
