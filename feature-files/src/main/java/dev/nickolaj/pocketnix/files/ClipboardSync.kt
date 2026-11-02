package dev.nickolaj.pocketnix.files

import dev.nickolaj.pocketnix.agent.Wire
import org.json.JSONArray
import org.json.JSONObject

/**
 * Android's clipboard as the app sends it: its [text] ("" for a clip without
 * text), its MIME [types], `ClipDescription.getTimestamp()` and whether it's
 * [sensitive] (`ClipDescription.EXTRA_IS_SENSITIVE`, a password manager's).
 */
data class ClipSnapshot(val text: String, val types: List<String>, val timestamp: Long, val sensitive: Boolean = false) {
    val isText get() = types.any { it.startsWith("text/") }

    /** The set-clipboard request (go/internal/protocol's Request) that hands this clip to the agent. */
    fun request(): JSONObject = JSONObject().put("type", Wire.TYPE_SET_CLIPBOARD).put("text", text).put("types", JSONArray(types)).put("sensitive", sensitive)
}

/**
 * What the guest has of the clipboard, which decides whether Android's
 * clipboard, seen on focus, is news to it. Immutable: each transition
 * returns a whole new state.
 */
data class ClipboardSync(private val sent: ClipSnapshot? = null, private val guestText: String? = null) {
    /**
     * Whether [clip] is news to the guest: neither the clip last sent nor a
     * guest's text copy coming back. A text clip matches by content, types
     * and sensitivity, any other by its timestamp too, so a second image of
     * one type is sent.
     */
    fun isNew(clip: ClipSnapshot): Boolean {
        if (clip.isText && clip.text == guestText) return false
        val last = sent ?: return true
        if (last.types != clip.types || last.text != clip.text || last.sensitive != clip.sensitive) return true
        return !clip.isText && last.timestamp != clip.timestamp
    }

    /** The guest has [clip]. */
    fun sent(clip: ClipSnapshot) = ClipboardSync(sent = clip)

    /**
     * This state once [clip], sent when the state was [before], reached the
     * guest. A guest copy that landed meanwhile may have reached the agent
     * before or after [clip], so what the guest holds is unknown: the next
     * focus sends again.
     */
    fun afterSend(before: ClipboardSync, clip: ClipSnapshot) = if (this === before) before.sent(clip) else ClipboardSync()

    /**
     * This state on a new connection to an agent. The agent's clipboard is in
     * memory and its Hello doesn't say whether it restarted, so what was sent
     * may be gone: the next focus sends it again. A guest's copy stays known,
     * so it still isn't handed back.
     */
    fun newConnection() = ClipboardSync(guestText = guestText)

    /**
     * A guest copy is on Android's clipboard: its [text], or null for typed
     * data. Whatever the app sent before is no longer the guest's.
     */
    fun guestCopied(text: String?) = ClipboardSync(guestText = text)
}

/**
 * A guest copy pushed to the app (`guest-clipboard`, or `guest-clipboard-data`
 * for typed data, whose [text] is null), and whether it's [sensitive]: a
 * secret Android should keep out of its previews.
 */
data class GuestCopy(val text: String?, val sensitive: Boolean) {
    companion object {
        /** The guest copy in [msg], or null for any other push. */
        fun parse(msg: JSONObject): GuestCopy? = when (msg.optString("type")) {
            Wire.TYPE_GUEST_CLIPBOARD -> GuestCopy(msg.optString("text"), msg.optBoolean("sensitive"))
            Wire.TYPE_GUEST_CLIPBOARD_DATA -> GuestCopy(null, msg.optBoolean("sensitive"))
            else -> null
        }
    }
}
