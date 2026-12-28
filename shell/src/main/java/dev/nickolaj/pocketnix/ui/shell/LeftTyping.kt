package dev.nickolaj.pocketnix.ui.shell

/** The pages, by whatever [P] names one, that had the keyboard up when the strip last left them. */
internal class LeftTyping<P : Any> {
    private val pages = HashSet<P>()
    private var at: P? = null
    private var typing = false

    /** The strip's page passes the keyboard on as it is, up or put away. */
    private var passesOn = false

    /** Another page is in front, if only in the overview, and the keyboard was [up] until now. */
    fun leaving(up: Boolean) {
        typing = typing || up
    }

    /**
     * The strip rests on [to] at full size, which leaves the page before that. Whether [to] is to have the keyboard again.
     * A [terminal] passes it on to the next page as it is: gone there, the person has put it away.
     */
    fun landed(to: P, terminal: Boolean): Boolean {
        val left = at
        val again = left != null && left != to && !passesOn && to in pages
        if (left != null && left != to) if (typing) pages += left else pages -= left
        at = to
        typing = false
        passesOn = terminal
        return again
    }
}
