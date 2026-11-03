package dev.nickolaj.pocketnix.core

private const val PEER_TEXT_MAX = 200

// Line breaks count as control characters unless kept: one peer string mustn't read as several lines of ours.
private fun isUnsafe(c: Char, keepLines: Boolean): Boolean = when {
    keepLines && c == '\n' -> false

    Character.isISOControl(c) -> true

    // The formatting marks and overrides that can reorder or hide what's shown.
    c.code == 0x061C || c.code in 0x200B..0x200F || c.code in 0x202A..0x202E || c.code in 0x2060..0x206F || c.code == 0xFEFF -> true

    else -> false
}

/**
 * [text] from a peer, fit to show as the app's own: without control or bidi
 * characters, at most [max] long. A machine or agent may say anything here, on
 * the status line, in a banner or in the debug dump, which reaches a terminal.
 */
fun peerText(text: String, max: Int = PEER_TEXT_MAX, keepLines: Boolean = false): String {
    val clean = text.filterNot { isUnsafe(it, keepLines) }
    return if (clean.length <= max) clean else clean.take(max) + "…"
}
