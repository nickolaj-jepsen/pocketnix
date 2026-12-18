package dev.nickolaj.pocketnix.terminal

/** How one [PtyBackend]'s stream ended, and what its tab says about it. */
sealed interface PtyEnd {
    /** Shown in place of an exit status; null to show the status. */
    val text: String?

    /** Whether the agent may still hold the session, for a later attach to continue. */
    val kept: Boolean

    /** The session's program ended; [status] as [TerminalBackend.Sink.onExit]'s. */
    data class Exited(val status: Int) : PtyEnd {
        override val text = null
        override val kept = false
    }

    /** Closed from this side. [kept] when that was while a reattach dialled and the dial then failed: the agent wasn't told. */
    data class HungUp(override val kept: Boolean) : PtyEnd {
        override val text = null
    }

    /** The link went under the session. */
    data class Lost(override val kept: Boolean) : PtyEnd {
        override val text = LOST_TEXT
    }

    /** The agent no longer has the session a reattach named. */
    data object Gone : PtyEnd {
        override val text = GONE_TEXT
        override val kept = false
    }

    /** The agent refused the stream; not [kept] when asking again won't change that. */
    data class Refused(val message: String?, override val kept: Boolean) : PtyEnd {
        override val text = "The agent refused the session: $message"
    }

    /** The dial failed, which leaves a session being reattached as it was. */
    data class Unreachable(val message: String?, override val kept: Boolean) : PtyEnd {
        override val text = "Couldn't reach the agent: $message"
    }

    /** A garbled answer, or an error in taking the output. */
    data class Failed(val message: String, override val kept: Boolean) : PtyEnd {
        override val text = "Session failed: $message"
    }

    companion object {
        const val LOST_TEXT = "Connection to the guest lost"
        const val GONE_TEXT = "The guest no longer has this session"
    }
}
