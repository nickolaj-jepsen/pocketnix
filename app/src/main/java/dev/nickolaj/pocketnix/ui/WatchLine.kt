package dev.nickolaj.pocketnix.ui

import dev.nickolaj.pocketnix.WatchState

/** What a watch brings while its machine is disconnected, or why it can't. [state] is null before it dials, and [sessions] until the machine answered. */
internal fun watchLine(state: WatchState?, sessions: List<String>?): String = when (state) {
    null, WatchState.Connecting -> WATCH_ON
    WatchState.Up -> if (sessions.isNullOrEmpty()) WATCH_ON else "${sessions.size} ${if (sessions.size == 1) "terminal" else "terminals"}: ${sessions.joinToString()}"
    is WatchState.Unreachable -> "no notifications: ${state.reason}"
    WatchState.TooOld -> "no notifications: the agent there is too old. Update it, then turn notifications off and on."
    is WatchState.Failed -> "no notifications: ${state.reason}"
}

private const val WATCH_ON = "notifications on"
