package dev.nickolaj.pocketnix.ui.shell

/** The pages that had the keyboard up when the strip last left them. */
internal class LeftTyping {
    private val pages = HashSet<Focus>()
    private var at: Focus? = null
    private var typing = false

    operator fun contains(page: Focus) = page in pages

    /** Another page is in front, if only in the overview, and the keyboard was [up] until now. */
    fun leaving(up: Boolean) {
        typing = typing || up
    }

    /** The strip rests on [to] at full size, which leaves the page before that. */
    fun landed(to: Focus) {
        val left = at
        if (left != null && left != to) if (typing) pages += left else pages -= left
        at = to
        typing = false
    }
}
