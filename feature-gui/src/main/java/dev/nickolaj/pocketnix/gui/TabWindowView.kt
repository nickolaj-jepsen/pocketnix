package dev.nickolaj.pocketnix.gui

import android.content.Context
import android.graphics.Color
import android.view.PointerIcon
import android.widget.FrameLayout
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.PageFlags
import dev.nickolaj.pocketnix.coreui.PageHost

/**
 * A guest window in the main screen: in a terminal tab, shown in place of the
 * TerminalView while its tab is selected, or on [page] of the shell's strip.
 * It's what [GuiWindowActivity] is for a window with its own task. Made when
 * it's to show and [release]d after; the window itself stays in the session.
 */
internal class TabWindowView(
    context: Context,
    private val session: GuiSession,
    override val windowId: Int,
    page: PageHost? = null,
    /** The compositor that numbered the window, as a page may outlive it; null for any. */
    instance: String? = null
) : WindowHost {
    val view: FrameLayout = FrameLayout(context)
    private var bound = false
    private var released = false
    private val presence = ViewPresence("tab window ${windowId.u}", view, page) { bound }

    override val surface: WindowSurface = WindowSurface(context, session, this, { bound }, mayType = { presence.focused }, flags = presence::windowFlags)

    init {
        bound = session.bindTab(this, windowId, instance)
        view.setBackgroundColor(Color.BLACK)
        presence.show(surface)
    }

    /** What the strip says of the page. */
    fun flags(f: PageFlags) = presence.flags(f)

    /** Lets go of the window, unless another view has it by now. Can be called again. */
    fun release() = guard("tab window ${windowId.u}: release") {
        if (released) return@guard
        released = true
        surface.release()
        if (bound) session.unbind(this, userClosed = false)
        bound = false
    }

    // The main screen drops the tab or page, and with it this view.
    override fun dismiss() {
        bound = false
    }

    override fun toplevelChanged() = surface.refresh()

    override fun settingsChanged() = surface.refresh()

    override fun cursor(name: String) {
        if (!bound) return
        surface.view.pointerIcon = PointerIcon.getSystemIcon(view.context, GuiWindowActivity.pointerType(name))
        surface.cursor(name)
    }

    // There's nothing to minimize to.
    override fun minimize() {}

    override fun fullscreen(on: Boolean) = presence.fullscreen(on)

    override fun drawn() = presence.drawn()
}
