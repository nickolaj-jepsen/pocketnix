package dev.nickolaj.pocketnix.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import dev.nickolaj.pocketnix.Vm
import dev.nickolaj.pocketnix.WatchState

/** What a watch brings while its machine is disconnected, or why it can't. [state] is null before it dials, and [sessions] until the machine answered. */
internal fun watchLine(state: WatchState?, sessions: List<String>?): String = when (state) {
    null, WatchState.Connecting -> WATCH_ON
    WatchState.Up -> if (sessions.isNullOrEmpty()) WATCH_ON else "${sessions.size} ${if (sessions.size == 1) "terminal" else "terminals"}: ${sessions.joinToString()}"
    is WatchState.Unreachable -> "no notifications: ${state.reason}"
    WatchState.TooOld -> "no notifications: the agent there is too old. Update it, then turn notifications off and on."
    is WatchState.Failed -> "no notifications: ${state.reason}"
}

/** [watchLine] under the switch that turned the watch on, which needn't say so itself. */
internal fun watchDetail(state: WatchState?, sessions: List<String>?): String? = watchLine(state, sessions).takeIf { it != WATCH_ON }?.replaceFirstChar(Char::uppercase)

/** The terminals on machine [id] that its watch in [state] knows of, read once it's up; null while the host itself is [up]. */
@Composable
internal fun watchedSessions(vm: Vm, id: String, state: WatchState?, up: Boolean): List<String>? {
    val reads = !up && state == WatchState.Up
    val sessions by produceState<List<String>?>(null, id, reads) { value = if (reads) vm.watches.sessions(id) else null }
    return sessions
}

private const val WATCH_ON = "notifications on"
