package dev.nickolaj.pocketnix.core

/**
 * One guest the app knows; one is active at a time, and others may be watched
 * beside it ([Remote.watch]). The list lives in `filesDir/guests.json`.
 *
 * A guest's preferences are the app's preference files named [prefsName], and
 * its files live under [filesDir]. The local record keeps the preference
 * and file names from before guest records, so an upgrade moves nothing. An
 * intent naming no guest (a pinned shortcut) means the local one.
 */
sealed interface GuestRecord {
    val id: String
    val name: String

    /** The preference file holding this guest's part of [base]. */
    fun prefsName(base: String): String = if (id == LOCAL_ID) base else "$base-$id"

    /** The directory holding this guest's files, relative to `filesDir`: "" for the local guest. */
    val filesDir: String get() = if (id == LOCAL_ID) "" else "guests/$id"

    /** The phone's own VM; there is one per app, as AVF's VM name is process-wide. */
    data class Local(override val name: String, val engineId: String) : GuestRecord {
        override val id: String get() = LOCAL_ID
    }

    /** An agent on another machine. Its [id] is never [LOCAL_ID] and is safe as a file name. */
    data class Remote(
        override val id: String,
        override val name: String,
        val transport: Transport,
        val host: String,
        val port: Int,
        val user: String,
        /** The agent's unix socket on the remote (ssh), blank to ask the machine for its user's; unused (tcp). */
        val socketPath: String,
        /** The host key's fingerprint pinned on first use; null until then. */
        val hostKey: String?,
        /** The user wants its notifications also while another guest is active. */
        val watch: Boolean = false
    ) : GuestRecord

    enum class Transport {
        SSH,

        /** A plain TCP agent, debug builds only. */
        TCP
    }

    companion object {
        const val LOCAL_ID = "local"
    }
}
