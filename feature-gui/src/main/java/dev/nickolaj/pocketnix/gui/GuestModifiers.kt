package dev.nickolaj.pocketnix.gui

/**
 * The modifiers and locks the guest was last told of, as MOD_* bits. One per
 * [WindowSession]: the guest has one keyboard for all windows, and Android tells
 * of its locks only with an event, so they outlive the surface that heard it.
 * Main thread only.
 */
class GuestModifiers {
    private var locks = 0

    // The last MODIFIERS and its window; null once a KEY may have changed what it said.
    private var told: Pair<Int, Int>? = 0 to 0

    /** What [window]'s client has: the locks alone when it wasn't the last one told, as losing the keyboard lets keys go. */
    internal fun of(window: Int): Int = told?.takeIf { it.first == window }?.second ?: locks

    /** The MODIFIERS that gives [window] the bits [mods], and the guest's keyboard with them. */
    internal fun tell(window: Int, mods: Int): ByteArray {
        locks = mods and (GuiWire.MOD_CAPS or GuiWire.MOD_NUM)
        told = window to mods
        return Gui.modifiers(window, mods)
    }

    /** As [tell]; null when the guest has [mods] already, held ones in [window]. */
    internal fun tellChanged(window: Int, mods: Int): ByteArray? {
        val (toldWindow, last) = told ?: return tell(window, mods)
        val here = toldWindow == window || mods and HELD == 0
        return if (mods == last && here) null else tell(window, mods)
    }

    /** The MODIFIERS for [window] gaining the focus: the locks alone, as Android says what's held only with an event. */
    internal fun focused(window: Int): ByteArray = tell(window, locks)

    /** A KEY went out that changes the guest's modifiers in a way no event has told yet. */
    internal fun unsure() {
        told = null
    }

    private companion object {
        const val HELD = GuiWire.MOD_SHIFT or GuiWire.MOD_CTRL or GuiWire.MOD_ALT or GuiWire.MOD_LOGO
    }
}
