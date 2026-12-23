package dev.nickolaj.pocketnix.gui

/** A guest window: [tab] is the agent id of the terminal tab it follows, or was started from. */
data class WindowTab(
    val id: Int,
    val tab: String,
    val title: String,
    /** The app-list entry it belongs to, or "". */
    val app: String = "",
    /** The launch that opened it, or "". */
    val launch: String = "",
    /** The id of the guest it's in. */
    val host: String = "",
    /** The compositor that numbered it: [id]s start over with the next one. */
    val instance: String = "",
    /** It was there before the connection that brought it, and wasn't being waited for. */
    val restored: Boolean = false
)

/** What names window [id] of compositor [instance] outside it: [id]s start over with the next compositor. */
fun windowKeyId(instance: String, id: Int): String = "$instance/${id.u}"

/** The guest's windows at one moment: read one by one, a window on its way from one list to the other would look closed. */
data class GuiWindows(
    /** The id of the active guest, whose windows these are but for those a switch has yet to close. */
    val host: String,
    /** Shown in the main screen, in the order they mapped. */
    val inApp: List<WindowTab> = emptyList(),
    /** Shown in a task of their own. */
    val ownTask: List<WindowTab> = emptyList(),
    /** [host] has told of all it has; without it, a window that isn't here may still exist. */
    val complete: Boolean = false
)

/** One entry of the terminal screen's tab bar. */
sealed interface TabStripItem<out T> {
    data class Terminal<T>(val tab: T) : TabStripItem<T>
    data class Window(val window: WindowTab) : TabStripItem<Nothing>
}

/**
 * The tab bar: each terminal of [terminals] followed by the windows that
 * name its [agentId], then the windows whose terminal the bar doesn't have
 * (it closed, or the id is from before an agent restart). Windows keep
 * [windows]' order.
 */
fun <T> tabStrip(terminals: List<T>, agentId: (T) -> String, windows: List<WindowTab>): List<TabStripItem<T>> {
    val placed = HashSet<Int>()
    val strip = ArrayList<TabStripItem<T>>(terminals.size + windows.size)
    for (t in terminals) {
        strip += TabStripItem.Terminal(t)
        val id = agentId(t)
        if (id.isEmpty()) continue
        for (w in windows) if (w.tab == id && placed.add(w.id)) strip += TabStripItem.Window(w)
    }
    for (w in windows) if (placed.add(w.id)) strip += TabStripItem.Window(w)
    return strip
}

/** What shows a guest window: its own task's [GuiWindowActivity], or the main screen's [TabWindowView]. */
interface WindowHost {
    val windowId: Int

    /** Stop showing the window, without asking the client to close: the guest unmapped it, or it moved. */
    fun dismiss()

    /** What shows the window's layers; null before it's bound. */
    val surface: WindowSurface?

    /** The toplevel changed: its title, app id, app-list entry, size or minimum. */
    fun toplevelChanged()

    /** The app's settings changed (docs/gui.md, Size): they apply at once. */
    fun settingsChanged()

    fun cursor(name: String)

    /** The client asked to be minimized. */
    fun minimize()

    /** The client asked to enter or leave full screen. */
    fun fullscreen(on: Boolean)

    /** The window's first picture is on screen, since [surface] got its layer: a surface that went and came back tells again. */
    fun drawn() {}
}
