package dev.nickolaj.pocketnix.ui

import dev.nickolaj.pocketnix.WatchState
import dev.nickolaj.pocketnix.core.GuestRecord

/** What the watch of [record] is doing, null while it's off. [state] is null without one, and [sessions] until the machine answered. */
internal fun watchLine(record: GuestRecord.Remote, active: Boolean, state: WatchState?, sessions: List<String>?): String? = when {
    !record.watch -> null

    active -> "Watched while another guest is active."

    else -> when (state) {
        null, WatchState.Connecting -> "Connecting…"
        WatchState.Up -> watchingLine(sessions)
        is WatchState.Unreachable -> state.reason
        WatchState.TooOld -> "The agent there is too old to be watched. Update it, then turn this off and on."
        is WatchState.Failed -> state.reason
    }
}

private fun watchingLine(sessions: List<String>?): String = when {
    sessions == null -> "Watching."
    sessions.isEmpty() -> "Watching. No terminals."
    else -> "Watching. ${sessions.size} ${if (sessions.size == 1) "terminal" else "terminals"}: ${sessions.joinToString()}"
}
