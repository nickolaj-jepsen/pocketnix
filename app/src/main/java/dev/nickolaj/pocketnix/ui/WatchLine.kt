package dev.nickolaj.pocketnix.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import dev.nickolaj.pocketnix.Vm
import dev.nickolaj.pocketnix.WatchState
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.LinkFailure
import dev.nickolaj.pocketnix.core.VmPhase

/** What a watch brings while its machine is disconnected, or why it can't in a few words. [state] is null before it dials, and [sessions] until the machine answered. */
internal fun watchLine(state: WatchState?, sessions: List<String>?): String = state.failure?.let { "no notifications: ${it.short}" } ?: terminals(sessions) ?: "notifications on"

/** [watchLine] under the switch that turned the watch on, which needn't say so itself, with the reason in full. */
internal fun watchDetail(state: WatchState?, sessions: List<String>?): String? = state.failure?.let { "No notifications: ${it.message}" } ?: terminals(sessions)

/**
 * [status] of a watched machine that isn't connected, with [watchLine]. A watch that reached the agent disproves why the
 * connect failed, and one that failed as well leaves that as the reason.
 */
internal fun watchedLine(status: GuestStatus, state: WatchState?, sessions: List<String>?): String = when {
    status.phase !is VmPhase.Failed || state == WatchState.Up || state == WatchState.TooOld -> "${status.short} · ${watchLine(state, sessions)}"
    state.failure != null -> "${status.line} · no notifications"
    else -> status.line
}

private fun terminals(sessions: List<String>?): String? = sessions?.takeIf { it.isNotEmpty() }?.let { "${it.size} ${if (it.size == 1) "terminal" else "terminals"}: ${it.joinToString()}" }

/** Why this watch brings nothing; null while it does or may yet. */
private val WatchState?.failure: LinkFailure?
    get() = when (this) {
        is WatchState.Unreachable -> reason
        is WatchState.Failed -> reason
        WatchState.TooOld -> LinkFailure("the agent there is too old. Update it, then turn notifications off and on.", "the agent there is too old")
        null, WatchState.Connecting, WatchState.Up -> null
    }

/** The terminals on machine [id] that its watch in [state] knows of, read once it's up; null while the host itself is [up]. */
@Composable
internal fun watchedSessions(vm: Vm, id: String, state: WatchState?, up: Boolean): List<String>? {
    val reads = !up && state == WatchState.Up
    val sessions by produceState<List<String>?>(null, id, reads) { value = if (reads) vm.watches.sessions(id) else null }
    return sessions
}
