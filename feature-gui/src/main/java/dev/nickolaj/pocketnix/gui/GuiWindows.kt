package dev.nickolaj.pocketnix.gui

import android.widget.FrameLayout
import dev.nickolaj.pocketnix.core.Origin
import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.WindowKind
import dev.nickolaj.pocketnix.core.guestWindowKeyId
import dev.nickolaj.pocketnix.coreui.PageFlags

/** A guest window: [tab] is the agent id of the terminal tab it was started from, or "". */
data class GuiWindow(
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
    val restored: Boolean = false,
    val kind: WindowKind = WindowKind.WINDOW,
    /** Its docking on a monitor, by a number each has of its own; 0 for a window on the phone. */
    val docking: Int = 0,
    /** While it's on a monitor: whether it's full screen there. */
    val fullscreen: Boolean = false
) {
    /** What the strip knows it by, and finds it again by after the app restarts. */
    val key: WindowKey get() = WindowKey(host, kind, if (kind == WindowKind.DESKTOP) kind.wire else windowKeyId(instance, id))

    /** What opened it, for the strip. */
    val origin: Origin
        get() = when {
            // Only the app opens the desktop.
            kind == WindowKind.DESKTOP -> Origin.User

            restored -> Origin.Restored

            else -> Origin.Guest(terminal = tab, launch = launch)
        }
}

/** The [WindowKey.id] of window [id] of compositor [instance]: [id]s start over with the next compositor. */
fun windowKeyId(instance: String, id: Int): String = guestWindowKeyId(instance, id)

/** The guest's windows at one moment: read one by one, a window on its way from one list to the other would look closed. */
data class GuiWindows(
    /** The id of the active guest, whose windows these are but for those a switch has yet to close. */
    val host: String,
    /** Shown in the strip, in the order they mapped. */
    val inApp: List<GuiWindow> = emptyList(),
    /** Shown in a task of their own. */
    val ownTask: List<GuiWindow> = emptyList(),
    /** [host] has told of all it has; without it, a window that isn't here may still exist. */
    val complete: Boolean = false
)

/** What shows a guest window: a [PageWindow] in the strip, its own task's [GuiWindowActivity], or on a monitor a [DockedWindow]. */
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

/** A window's page in the strip: its [WindowHost], but for a [PadPage]. */
interface PageWindow : WindowHost {
    val view: FrameLayout

    /** [dev.nickolaj.pocketnix.coreui.PageView.edgeSwipes]. */
    val edgeSwipes: Boolean get() = true

    /** What the strip says of the page. */
    fun flags(f: PageFlags)
}
