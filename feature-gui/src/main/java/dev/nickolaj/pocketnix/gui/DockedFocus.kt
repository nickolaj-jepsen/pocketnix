package dev.nickolaj.pocketnix.gui

/**
 * Whether the guest hears that a window on a monitor has the keys. Two Android
 * windows can give it them: the one on the monitor, and the phone's while its
 * trackpad is the page in front. Main thread only.
 */
internal class DockedFocus(private val timer: Timer, private val changed: (Boolean) -> Unit) {
    /** What the guest is to hear. */
    var focused = false
        private set

    private var monitor = false
    private var page = false
    private var phone = false
    private val fall = Runnable { tell(false) }

    /** The window on the monitor gained or lost Android's window focus. */
    fun monitor(focused: Boolean) {
        monitor = focused
        update()
    }

    /** The trackpad's page is the one in front of the strip, or isn't, in a window [phone] has Android's window focus in; neither without a page. */
    fun pad(page: Boolean, phone: Boolean) {
        this.page = page
        this.phone = phone
        update()
    }

    private fun update() {
        when {
            monitor || (page && phone) -> tell(true)

            // Another page has the keys, and says so itself.
            phone -> tell(false)

            // Perhaps on their way from one window to the other.
            focused -> timer.schedule(HOLD_MS, fall)
        }
    }

    private fun tell(on: Boolean) {
        timer.cancel(fall)
        if (on == focused) return
        focused = on
        changed(on)
    }

    companion object {
        // Longer than Android takes between telling one window and the other, up to 102 ms seen on 17:
        // a pulse would release held keys and end the text input.
        const val HOLD_MS = 200L
    }
}
