package dev.nickolaj.pocketnix.gui

import android.view.View
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.PageFlags
import dev.nickolaj.pocketnix.coreui.PageHost

/**
 * Whether a window's view in the main screen shows and has the focus. A page
 * of the shell's strip ([page] set) hears it through [flags], and until then
 * has neither. A terminal tab's view shows while it's attached, and takes the
 * view focus as it is. Main thread only.
 */
internal class ViewPresence(private val what: String, private val view: FrameLayout, private val page: PageHost?, private val bound: () -> Boolean) {
    private var pageFlags: PageFlags? = page?.let { PageFlags() }
    private lateinit var surface: WindowSurface

    /** Whether the window may take the view focus, and show or hide the keyboard. */
    val focused: Boolean get() = pageFlags?.focused != false

    private val focusListener = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
        guard("$what: focus") {
            surface.ime.windowFocus(focused)
            surface.pushState()
            if (focused && this.focused && bound()) surface.input.focused()
        }
    }

    /** What the guest hears of the window, its surface being [attached]. */
    fun windowFlags(attached: Boolean) = windowFlags(pageFlags, attached, view.hasWindowFocus())

    /** Puts [s] in the view, with the keys that reach it. */
    fun show(s: WindowSurface) {
        surface = s
        s.view.setOnKeyListener { _, _, e -> guard("$what: key", false) { bound() && focused && s.key(e) } }
        view.addView(s.root)
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                v.viewTreeObserver.addOnWindowFocusChangeListener(focusListener)
                // Keys go to the focused view: take it from the terminal once this has been placed.
                s.view.post { guard("$what: view focus") { if (focused) s.view.requestFocus() } }
            }

            override fun onViewDetachedFromWindow(v: View) {
                v.viewTreeObserver.removeOnWindowFocusChangeListener(focusListener)
            }
        })
    }

    /** The strip's word on the page; nothing for a tab's view. */
    fun flags(f: PageFlags) = guard("$what: flags") {
        val old = pageFlags ?: return@guard
        if (f == old) return@guard
        pageFlags = f
        if (f.focused != old.focused) surface.ime.pageFocus(f.focused)
        if (f.focused && !old.focused) surface.view.requestFocus()
        surface.pushState()
        if (f.focused && !old.focused && bound() && view.hasWindowFocus()) surface.input.focused()
    }

    /** The client asks for full screen, which a tab is no place for. */
    fun fullscreen(on: Boolean) {
        page?.fullscreen(on)
    }

    fun drawn() {
        page?.drawn()
    }

    companion object {
        /** What the guest hears of a window, from its [page]'s flags, or null for a terminal tab's, and its view's state. */
        fun windowFlags(page: PageFlags?, attached: Boolean, windowFocus: Boolean) = WindowSurface.Flags(
            focused = attached && windowFocus && page?.focused != false,
            visible = attached && page?.visible != false,
            // Tiled into the main screen: no shadows or rounded corners to draw.
            maximized = true,
            fullscreen = page?.fullscreen == true
        )
    }
}
