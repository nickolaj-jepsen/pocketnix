package dev.nickolaj.pocketnix.core

import kotlinx.coroutines.flow.StateFlow

/**
 * A remote's host key that isn't its pin, which nothing connects past until the
 * user confirms [offered] (D19's first use and changed key alike).
 */
data class HostKeyRefusal(
    /** The guest record's id. */
    val guest: String,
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
