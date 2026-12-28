package dev.nickolaj.pocketnix.terminal

/** How one [PtyBackend]'s stream ended, and what its tab says about it. */
sealed interface PtyEnd {
    /** Shown in place of an exit status, for a session on [host], with what [TerminalController.enter] then does; null to show the status. */
    fun text(host: String): String?

    /** Whether the agent may still hold the session, for a later attach to continue. */
    val kept: Boolean

    /** What it was, for a session that is over; the transcript has the [text]. */
    val brief: String get() = ENDED

    /** The session's program ended; [status] as [TerminalBackend.Sink.onExit]'s. */
    data class Exited(val status: Int) : PtyEnd {
        override fun text(host: String) = null
        override val kept = false
        override val brief
            get() = when {
                status == 0 -> "Exited"
                status > 0 -> "Exited (code $status)"
                else -> "Exited (signal ${-status})"
            }
    }

    /** Closed from this side. [kept] when that was while a reattach dialled and the dial then failed: the agent wasn't told. */
    data class HungUp(override val kept: Boolean) : PtyEnd {
        override fun text(host: String) = null
    }

    /** The link went under the session. */
    data class Lost(override val kept: Boolean) : PtyEnd {
        override fun text(host: String) = "Connection to $host lost" + (if (kept) "" else ", and this session with it") + enter()
    }

    /** The agent no longer has the session a reattach named. */
    data object Gone : PtyEnd {
        override fun text(host: String) = "This session no longer runs on $host" + enter()
        override val kept = false
    }

    /** The agent refused the stream; not [kept] when asking again won't change that. */
    data class Refused(val message: String?, override val kept: Boolean) : PtyEnd {
        override fun text(host: String) = "The agent refused the session: $message" + enter()
    }

    /** The dial failed, which leaves a session being reattached as it was. */
    data class Unreachable(val message: String?, override val kept: Boolean) : PtyEnd {
        override fun text(host: String) = "Couldn't reach $host: $message" + enter()
    }

    /** A garbled answer, or an error in taking the output. */
    data class Failed(val message: String, override val kept: Boolean) : PtyEnd {
        override fun text(host: String) = "Session failed: $message" + enter()
    }

    companion object {
        const val ENDED = "Ended"
    }
}

private fun PtyEnd.enter() = if (kept) " - press Enter to try again" else PRESS_ENTER_TO_CLOSE

/** What Enter does in a terminal that is over ([TerminalController.enter]). */
internal const val PRESS_ENTER_TO_CLOSE = " - press Enter to close"
