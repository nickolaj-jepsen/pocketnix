package dev.nickolaj.pocketnix.terminal.ghostty

/**
 * A cursor's blink, timed as desktop Ghostty's renderer times it. Output brings the
 * cursor back and starts its time over, at most every [RESET_MS]: that's what keeps
 * it solid under typing, by the echo; desktop doesn't look at the keys themselves.
 *
 * [schedule] asks for one [tick] after that many milliseconds, and [cancel] takes
 * that back. Nothing is scheduled unless [update] was last told it's wanted.
 */
internal class CursorBlink(private val schedule: (Long) -> Unit, private val cancel: () -> Unit, private val now: () -> Long) {
    /** Whether the cursor shows; always, while it isn't blinking. */
    var visible = true
        private set

    private var running = false
    private var lastReset: Long? = null

    /** Starts it, cursor showing, or stops it, the cursor left showing. */
    fun update(wanted: Boolean) {
        if (wanted == running) return
        running = wanted
        visible = true
        if (wanted) schedule(INTERVAL_MS) else cancel()
    }

    /** The time asked for is up. */
    fun tick() {
        if (!running) return
        visible = !visible
        schedule(INTERVAL_MS)
    }

    /** Output changed the screen. */
    fun outputArrived() {
        if (!running) return
        val at = now()
        val last = lastReset
        if (last != null && at - last <= RESET_MS) return
        lastReset = at
        visible = true
        cancel()
        schedule(INTERVAL_MS)
    }

    companion object {
        // Desktop Ghostty's CURSOR_BLINK_INTERVAL, in src/renderer/Thread.zig.
        const val INTERVAL_MS = 600L

        // The 500 ms its Termio holds between resets.
        const val RESET_MS = 500L
    }
}
