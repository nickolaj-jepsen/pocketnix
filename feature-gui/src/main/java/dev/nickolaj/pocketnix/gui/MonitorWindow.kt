package dev.nickolaj.pocketnix.gui

import android.content.Context
import android.view.KeyEvent
import android.view.PointerIcon
import android.view.View
import dev.nickolaj.pocketnix.core.featureHost
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.PageFlags
import dev.nickolaj.pocketnix.coreui.PageHost

/**
 * Window [windowId] on [monitor]: its surface there, and the one [PadView]
 * that works it from the phone, whichever [PadPage] shows that. Main thread
 * only.
 */
internal class MonitorWindow(
    private val app: Context,
    /** The monitor's. */
    context: Context,
    private val session: GuiSession,
    private val screen: AndroidMonitorScreen,
    override val windowId: Int,
    monitor: Monitor
) : DockedWindow {
    private val key = session.keyOf(windowId)
    private var bound = true

    /** The app's context, as it goes from page to page, and those from activity to activity. */
    val pad = PadView(app).apply {
        keepScreenOn = true
        // Not a page's: the pad outlives its pages, and would keep the last one's activity.
        setOnKeyListener { _, _, e -> guard("trackpad of window ${this@MonitorWindow.windowId.u}: key", false) { padKey(e) } }
    }

    // The page that has the pad, and what the strip said of it.
    private var page: PadPage? = null
    private var pageFlags = PageFlags()

    private val timer = MainTimer("window ${windowId.u}: focus")
    private val focus = DockedFocus(timer, ::focusChanged)
    private var onMonitor = false
    override val focused: Boolean get() = focus.focused

    val fullscreen: Boolean get() = session.fullscreen(windowId)

    override val surface: WindowSurface = WindowSurface(context, session, this, { bound }, WindowSurface.Remote(pad, monitor), mayType = ::mayType, flags = ::flags)

    // Without a window in sight there's no keyboard to show.
    private fun mayType() = pageFlags.focused && pad.windowVisibility == View.VISIBLE

    private fun flags(attached: Boolean) = WindowSurface.Flags(
        focused = attached && focus.focused,
        visible = attached,
        maximized = true,
        fullscreen = fullscreen
    )

    private fun focusChanged(on: Boolean) {
        surface.pushState()
        if (on && bound) surface.input.focused()
    }

    /** A key typed on the monitor: a shortcut of the shell's, or the window's. */
    fun key(e: KeyEvent): Boolean {
        if (!bound) return false
        if (key != null && app.featureHost.shellKey(e, key) { surface.key(it) }) return true
        return surface.key(e)
    }

    /** A key typed on the phone, which the shell didn't take. */
    private fun padKey(e: KeyEvent): Boolean = bound && pageFlags.focused && surface.key(e)

    /** The monitor's screen has Android's window focus, or lost it. */
    fun monitorFocus(on: Boolean) {
        onMonitor = on
        focus.monitor(on)
        if (on) surface.ime.touched()
    }

    override fun pad(context: Context, page: PageHost): PageWindow = PadPage(context, this, page).also {
        this.page = it
        pageFlags = PageFlags()
        focus.pad(page = false, phone = false)
    }

    /** What the strip says of [p], in a window that has Android's window focus, or not ([phone]). */
    fun pageChanged(p: PadPage, f: PageFlags, phone: Boolean) {
        if (p !== page) return
        val old = pageFlags
        pageFlags = f
        if (f.focused != old.focused) surface.ime.pageFocus(f.focused)
        if (f.focused && !old.focused) pad.requestFocus()
        focus.pad(f.focused, phone)
    }

    /** The phone's window with [p] gained or lost Android's window focus. */
    fun phoneFocus(p: PadPage, on: Boolean) {
        if (p !== page) return
        surface.ime.windowFocus(on)
        // The keys went to the monitor, where a text field that's clicked is to bring the keyboard up.
        if (!on && onMonitor) surface.ime.touched()
        focus.pad(pageFlags.focused, on)
    }

    /** [p] has given the pad back; nothing when a newer page has it. */
    fun left(p: PadPage) {
        if (p !== page) return
        page = null
        pageFlags = PageFlags()
        focus.pad(page = false, phone = false)
    }

    override fun dismiss() = guard("window ${windowId.u}: off the monitor") {
        if (!bound) return@guard
        surface.release()
        bound = false
        timer.cancelAll()
        screen.remove(this)
    }

    override fun toplevelChanged() = surface.refresh()

    override fun settingsChanged() = surface.refresh()

    override fun cursor(name: String) {
        surface.view.pointerIcon = PointerIcon.getSystemIcon(surface.view.context, GuiWindowActivity.pointerType(name))
        surface.cursor(name)
    }

    // There's nothing to minimize to.
    override fun minimize() {}

    override fun fullscreen(on: Boolean) {
        surface.pushState()
        screen.applyBars()
    }
}
