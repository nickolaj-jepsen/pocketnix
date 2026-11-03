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

/** An engine on another machine, which says why it can't reach that machine's agent. */
interface RemoteLinkStatus {
    /** Why the last dial failed, in the app's own words; null once one succeeds. */
    val dialFailure: StateFlow<String?>

    /** The machine refused the app's own key at the last login. */
    val keyRefused: StateFlow<Boolean>
}
