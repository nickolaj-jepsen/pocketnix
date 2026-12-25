package dev.nickolaj.pocketnix.gui

import android.content.Context
import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.PageFlags
import dev.nickolaj.pocketnix.coreui.PageHost

/**
 * The page of a window that shows on a monitor: the trackpad for it. The
 * window, its surface and the pad are [window]'s, which outlives its pages;
 * a page only shows the pad. Main thread only.
 */
internal class PadPage(context: Context, private val window: MonitorWindow, page: PageHost) : PageWindow {
    override val windowId: Int get() = window.windowId
    override val view: FrameLayout = FrameLayout(context)
    override val surface: WindowSurface get() = window.surface
    override val edgeSwipes: Boolean get() = false
    private val pad = window.pad
    private var pageFlags = PageFlags()

    private val focusListener = ViewTreeObserver.OnWindowFocusChangeListener { on -> guard("$what: focus") { window.phoneFocus(this, on) } }
    private val what get() = "trackpad of window ${windowId.u}"

    init {
        view.setBackgroundColor(Color.BLACK)
        // An older page may not have been released yet.
        (pad.parent as? ViewGroup)?.removeView(pad)
        view.addView(pad)
        pad.setOnKeyListener { _, _, e -> guard("$what: key", false) { window.padKey(e) } }
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                v.viewTreeObserver.addOnWindowFocusChangeListener(focusListener)
                // An activity made anew has the focus without being told.
                if (v.hasWindowFocus()) window.phoneFocus(this@PadPage, true)
                // Keys go to the focused view: take that focus once this has been placed.
                pad.post { guard("$what: view focus") { if (pageFlags.focused) pad.requestFocus() } }
            }

            override fun onViewDetachedFromWindow(v: View) {
                v.viewTreeObserver.removeOnWindowFocusChangeListener(focusListener)
                window.phoneFocus(this@PadPage, false)
            }
        })
        // Once attached, as a page is still being made here, and the strip has yet to get it.
        view.post {
            guard("$what: shown") {
                page.drawn()
                // The window's full screen is the monitor's: here it would hide the shell's bar.
                page.fullscreen(false)
            }
        }
    }

    override fun flags(f: PageFlags) {
        if (f == pageFlags) return
        pageFlags = f
        window.pageChanged(this, f, view.hasWindowFocus())
    }

    /** Lets go of the pad, unless a newer page has it by now. Can be called again. */
    fun release() {
        if (pad.parent === view) view.removeView(pad)
        window.left(this)
    }

    // It's the window that hosts, never its page.
    override fun dismiss() {}

    override fun toplevelChanged() {}

    override fun settingsChanged() {}

    override fun cursor(name: String) {}

    override fun minimize() {}

    override fun fullscreen(on: Boolean) {}
}
