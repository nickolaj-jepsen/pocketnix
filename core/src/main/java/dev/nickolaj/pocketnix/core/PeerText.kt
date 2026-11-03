package dev.nickolaj.pocketnix.core

private const val PEER_TEXT_MAX = 200

// Line breaks count unless kept: one peer string mustn't read as several lines of ours.
private fun isUnsafe(codePoint: Int, keepLines: Boolean): Boolean {
    if (keepLines && codePoint == '\n'.code) return false
    return when (Character.getType(codePoint).toByte()) {
        // Format holds what can reorder or hide what's shown: bidi controls, tag characters.
        Character.CONTROL, Character.FORMAT, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR, Character.SURROGATE -> true

        else -> false
    }
}

/**
 * [text] from a peer, fit to show as the app's own: without control, format or
 * line-separating characters, at most [max] code units long. A machine or agent may say
 * anything here, on the status line, in a banner or in the debug dump, which reaches a terminal.
 */
fun peerText(text: String, max: Int = PEER_TEXT_MAX, keepLines: Boolean = false): String {
    val clean = StringBuilder(minOf(text.length, max))
    var i = 0
    while (i < text.length) {
        val c = text.codePointAt(i)
        i += Character.charCount(c)
        if (isUnsafe(c, keepLines)) continue
        if (clean.length + Character.charCount(c) > max) return clean.append("…").toString()
        clean.appendCodePoint(c)
    }
    return clean.toString()
}
