package dev.nickolaj.pocketnix.gui

/**
 * When a window opens and closes the phone keyboard, and takes the view
 * focus for it. The shell's pages share one Android window, and so one
 * keyboard: a page does neither unless it's the one with the focus, which is
 * [allowed]. Main thread only.
 */
internal class WindowKeyboard(private val phone: Phone, private val allowed: () -> Boolean) {
    /** What it asks of Android for the window's view. */
    interface Phone {
        /** The keyboard is up, whichever view it's for. */
        val up: Boolean
        val windowFocused: Boolean

        fun focusView()
        fun show()
        fun hide()

        /** Runs [block] on the main thread, later. */
        fun post(block: () -> Unit)
    }

    // Opened with the button, so a session's end leaves it up.
    private var userOpened = false

    // Whether the keyboard was up when the window lost focus mid-session: the session that
    // follows focus coming back gets that, not a fresh keyboard, as Android's own fields do.
    private var restore: Boolean? = null

    // The keyboard button's show (or hide) waiting for window focus.
    private var pending: Boolean? = null

    /** The window's client focused a text input. */
    fun sessionStarted() {
        if (!allowed()) return
        phone.focusView()
        if (restore != false) phone.show()
        restore = null
    }

    fun sessionEnded() {
        if (!userOpened && allowed()) phone.hide()
    }

    /** See [WindowIme.toggleKeyboard]. */
    fun toggle() {
        val show = !phone.up
        if (phone.windowFocused) set(show) else pending = show
    }

    private fun set(show: Boolean) {
        if (!allowed()) return
        userOpened = show
        if (!show) return phone.hide()
        restore = null
        phone.focusView()
        phone.show()
    }

    /** The keyboard went away, by any means: a session's end hides it again. */
    fun hidden() {
        userOpened = false
    }

    /** The window gained or lost Android's window focus, a text input being focused [inSession]. */
    fun windowFocus(focused: Boolean, inSession: Boolean) {
        if (!focused && inSession && allowed()) restore = phone.up
        val show = pending ?: return
        if (!focused) return
        pending = null
        // While focus listeners run, the IMM may not serve the view yet.
        phone.post { if (phone.windowFocused) set(show) }
    }

    /** The window's page gained or lost the strip's focus. A text input it had before doesn't bring the keyboard back. */
    fun pageFocus(focused: Boolean) {
        if (focused) restore = false else userOpened = false
    }

    /** A touch went down on the window: a text field it focuses brings the keyboard up. */
    fun touched() {
        restore = null
    }
}
