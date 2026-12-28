package dev.nickolaj.pocketnix.core

/** What a window in the shell's strip is. [wire] is its name in the saved strip, so it never changes. */
enum class WindowKind(val wire: String) {
    TERMINAL("terminal"),

    /** A guest app's window. */
    WINDOW("window"),

    /** The whole guest desktop as one picture, from the video backend. */
    DESKTOP("desktop"),

    /** The VM's serial console. */
    CONSOLE("console")
}

/**
 * A window while the app runs. [host] is the guest's id, taken when the window is made: read later, it could
 * be another guest's after a switch. [id] is unique within [host] and [kind], over a restart of the guest's compositor too.
 */
data class WindowKey(val host: String, val kind: WindowKind, val id: String)

/** Where a window came from, which decides its place in the strip and whether it takes the focus. */
sealed interface Origin {
    /** The person opened it from the app. */
    data object User : Origin

    /** The terminal that opens by itself once a guest is up. */
    data object First : Origin

    /** It was there before this link to the guest. */
    data object Restored : Origin

    /** A guest program opened it: from the terminal with the agent's id [terminal], or by the launch [launch]. Either may be empty. */
    data class Guest(val terminal: String, val launch: String) : Origin
}

/** One window a feature has for the strip. */
class WindowEntry(
    val key: WindowKey,
    /** The id that finds this window again after the app restarts; empty until it's known, and another after a reopen. */
    val saved: String,
    /** The app's id, by which its windows are told to belong together; empty for none. */
    val app: String,
    val title: String,
    val origin: Origin,
    /** It wants to be looked at. */
    val attention: Boolean = false,
    /** What `:core-ui`'s `ShellPage` draws. */
    val page: FeatureContent,
    /** The window's menu, read each time it opens. */
    val menu: () -> List<MenuEntry> = { emptyList() },
    /** Closes it, or asks first; null when it can't be closed. */
    val close: (() -> Unit)? = null,
    /** Enters or leaves full screen; null when the window doesn't support it. */
    val setFullscreen: ((Boolean) -> Unit)? = null,
    /** It shows on a monitor, and [page] is what works it from here. */
    val onMonitor: Boolean = false,
    /** Shows it on the monitor, or here again; null while there's no monitor, and for a window that can't go there. */
    val setOnMonitor: ((Boolean) -> Unit)? = null,
    /** Whether it's full screen, for a window that is so without the phone's screen; null when the strip knows. */
    val fullscreen: Boolean? = null
)

/** The [WindowKey.id] of guest window [id] from compositor [instance]: [id]s start over with the next compositor. */
fun guestWindowKeyId(instance: String, id: Int): String = "$instance/${id.toUInt()}"

/** Matches strings formatted by [guestWindowKeyId]. */
val GUEST_WINDOW_LINK: Regex = Regex("[^/]+/[1-9][0-9]{0,9}")

/**
 * All the windows of [kinds] one feature has on [host]. A window that isn't among [entries] is gone only when the list is
 * [complete]; before that, or when [away] has its saved id, it exists and is shown elsewhere or not at all, and keeps its place.
 */
data class WindowList(
    val host: String = "",
    val kinds: Set<WindowKind> = emptySet(),
    val entries: List<WindowEntry> = emptyList(),
    val away: Set<String> = emptySet(),
    val complete: Boolean = false
)

/**
 * A request from a feature to focus [key] in the shell's strip. [byGuest] is true when a guest program asked for it
 * rather than the person. [seq] is monotonic so the same window can be requested twice. The person is about to type in one
 * that [types]: the keyboard comes with it. One [fromLauncher] holds only while the launcher is in front, as
 * [Origin.First] does for a new window.
 */
data class WindowFocusRequest(val seq: Long, val key: WindowKey, val byGuest: Boolean = false, val types: Boolean = false, val fromLauncher: Boolean = false)
