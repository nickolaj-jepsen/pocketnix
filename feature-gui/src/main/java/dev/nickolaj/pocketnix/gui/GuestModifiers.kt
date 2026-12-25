package dev.nickolaj.pocketnix.gui

/**
 * The modifiers and locks the guest was last told of, as MOD_* bits. One per
 * [WindowSession]: the guest has one keyboard for all windows, and Android tells
 * of its locks only with an event, so they outlive the surface that heard it.
 * Main thread only, but for [unsure].
 */
class GuestModifiers {
    private var locks = 0

    /** The window of the last MODIFIERS, which took the guest's keyboard there. */
    private var last = 0

    /** What the last MODIFIERS said; null once the guest may have something else. */
    @Volatile private var told: Int? = 0

    /** What [window]'s client has: the locks alone when it wasn't the last one told, as losing the keyboard lets keys go. */
    internal fun of(window: Int): Int = told?.takeIf { window == last } ?: locks

    /** The MODIFIERS that gives [window] the bits [mods], and the guest's keyboard with them. */
    internal fun tell(window: Int, mods: Int): ByteArray {
        locks = mods and (GuiWire.MOD_CAPS or GuiWire.MOD_NUM)
        last = window
        told = mods
        return Gui.modifiers(window, mods)
    }

    /** As [tell], for a key; null when the guest has [mods] already, held ones in [window]. */
    internal fun tellChanged(window: Int, mods: Int): ByteArray? {
        val here = window == last || mods and HELD == 0
        return if (mods == told && here) null else tell(window, mods)
    }

    /**
     * As [tell], for the mouse; null when [window]'s client has what [mods] holds: with nothing held, that's any
     * window but the last one told. A lock alone waits for a key, as it isn't worth moving the guest's keyboard.
     */
    internal fun tellHeld(window: Int, mods: Int): ByteArray? {
        val has = if (window == last) told?.and(HELD) else 0
        return if (has == mods and HELD) null else tell(window, mods)
    }

    /** The MODIFIERS for [window] gaining the focus: the locks alone, as Android says what's held only with an event. */
    internal fun focused(window: Int): ByteArray = tell(window, locks)

    /** What the guest was told may not hold any more; its keyboard is still where that went. Any thread. */
    internal fun unsure() {
        told = null
    }

    private companion object {
        const val HELD = GuiWire.MOD_SHIFT or GuiWire.MOD_CTRL or GuiWire.MOD_ALT or GuiWire.MOD_LOGO
    }
}
