package dev.nickolaj.pocketnix.gui

import android.view.View
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.PageFlags
import dev.nickolaj.pocketnix.coreui.PageHost

/**
 * Whether a window's view on [page] of the strip shows and has the focus: it
 * hears so through [flags], and until then does neither. Main thread only.
 */
internal class ViewPresence(private val what: String, private val view: FrameLayout, private val page: PageHost, private val bound: () -> Boolean) {
    private var pageFlags = PageFlags()
    private lateinit var surface: WindowSurface

    /** Whether the window may take the view focus, and show or hide the keyboard. */
    val focused: Boolean get() = pageFlags.focused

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
                // Keys go to the focused view: take that focus once this has been placed.
                s.view.post { guard("$what: view focus") { if (focused) s.view.requestFocus() } }
            }

            override fun onViewDetachedFromWindow(v: View) {
                v.viewTreeObserver.removeOnWindowFocusChangeListener(focusListener)
            }
        })
    }

    /** The strip's word on the page. */
    fun flags(f: PageFlags) = guard("$what: flags") {
        val old = pageFlags
        if (f == old) return@guard
        pageFlags = f
        if (f.focused != old.focused) surface.ime.pageFocus(f.focused)
        if (f.focused && !old.focused) surface.view.requestFocus()
        surface.pushState()
        if (f.focused && !old.focused && bound() && view.hasWindowFocus()) surface.input.focused()
    }

    fun fullscreen(on: Boolean) = page.fullscreen(on)

    fun drawn() = page.drawn()

    companion object {
        /** What the guest hears of a window, from its [page]'s flags and its view's state. */
        fun windowFlags(page: PageFlags, attached: Boolean, windowFocus: Boolean) = WindowSurface.Flags(
            focused = attached && windowFocus && page.focused,
            visible = attached && page.visible,
            // Tiled into the main screen: no shadows or rounded corners to draw.
            maximized = true,
            fullscreen = page.fullscreen
        )
    }
}
