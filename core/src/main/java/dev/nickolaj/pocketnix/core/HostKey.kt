package dev.nickolaj.pocketnix.core

import kotlinx.coroutines.flow.StateFlow

/**
 * A remote's host key that isn't its pin, which nothing connects past until the
 * user confirms [offered] (D19's first use and changed key alike).
 */
data class HostKeyRefusal(
    /** The guest record's id. */
    val guest: String,
    /** The address it was refused at, which the record may no longer have: an edit doesn't reach a connection under way. */
    val host: String,
    val port: Int,
    /** The fingerprint pinned, null on the first connection. */
    val pinned: String?,
    /** The fingerprint the machine showed, as `ssh-keygen -l` prints it. */
    val offered: String
)

/** An engine that checks a remote's host key against its record's pin. */
interface HostKeyChecking {
    /** Why the last connection was refused over its host key; null otherwise. */
    val refusedHostKey: StateFlow<HostKeyRefusal?>
}

/** Why a machine's agent can't be reached, in the app's own words but for [cause]. */
data class LinkFailure(
    /** In full, with what there is to do about it. */
    val message: String,
    /** In a few words, for a line in a list. */
    val short: String = message,
    /** What the system said, for a report. */
    val cause: String? = null
)

/** An engine on another machine, which says why it can't reach that machine's agent. */
interface RemoteLinkStatus {
    /** Why the last connect or dial failed; null once one succeeds, or after a stop. */
    val dialFailure: StateFlow<LinkFailure?>

    /** The machine refused the app's own key at the last login. */
    val keyRefused: StateFlow<Boolean>
}
