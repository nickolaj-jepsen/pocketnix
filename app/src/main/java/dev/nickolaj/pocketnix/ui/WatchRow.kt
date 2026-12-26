package dev.nickolaj.pocketnix.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.nickolaj.pocketnix.Vm
import dev.nickolaj.pocketnix.WatchState
import dev.nickolaj.pocketnix.core.GuestRecord

/** Whether [g] is watched, and how that's going. */
@Composable
internal fun WatchRow(vm: Vm, g: GuestRecord.Remote, active: Boolean) {
    val states by vm.watches.states.collectAsState()
    val state = states[g.id]
    var sessions by remember(g.id) { mutableStateOf<List<String>?>(null) }
    // Asked for only while someone looks: a push for each shell would wake the phone for nothing.
    LaunchedEffect(g.id, state == WatchState.Up) { sessions = if (state == WatchState.Up) vm.watches.sessions(g.id) else null }
    Row(
        Modifier.fillMaxWidth().toggleable(g.watch, role = Role.Switch) { vm.active.setWatch(g.id, it) },
        Arrangement.spacedBy(8.dp),
        Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text("Watch when another guest is active", style = MaterialTheme.typography.bodyMedium)
            watchLine(g, active, state, sessions)?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Switch(g.watch, onCheckedChange = null)
    }
}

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
