package dev.nickolaj.pocketnix.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.nickolaj.pocketnix.core.Banner
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.guard

/** [status] in one line, for the launcher's page and the status dialog. */
internal fun statusText(status: GuestStatus): String = when (val phase = status.phase) {
    VmPhase.Stopped -> status.short
    VmPhase.Stopping, VmPhase.Starting -> "${status.short}…"
    is VmPhase.Failed -> "Failed: ${phase.message}"
    is VmPhase.Running -> "Running · ${phase.host ?: "guest"}"
    is VmPhase.Refused -> "Agent refused: ${phase.reason}"
    VmPhase.AgentLate -> if (status.boots) "Booting (no agent yet)" else "Can't reach the agent"
    VmPhase.Booting -> if (status.boots) "Booting (waiting for the agent)" else status.short
}

@Composable
internal fun BannerLine(b: Banner) {
    val color = LocalContentColor.current.copy(alpha = 0.8f)
    val overflow = if (b.maxLines == Int.MAX_VALUE) TextOverflow.Clip else TextOverflow.Ellipsis
    val announced = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
    if (b.actions.isEmpty()) {
        Text(b.text, color = color, fontSize = 12.sp, maxLines = b.maxLines, overflow = overflow, modifier = announced.padding(horizontal = 8.dp))
        return
    }
    val buttons: @Composable () -> Unit = { for (a in b.actions) TextButton(onClick = { guard(a.label) { a.run() } }) { Text(a.label) } }
    if (b.actions.size > BUTTONS_BESIDE) {
        Column(announced.fillMaxWidth().padding(horizontal = 8.dp)) {
            Text(b.text, color = color, fontSize = 12.sp, maxLines = b.maxLines, overflow = overflow)
            FlowRow(Modifier.align(Alignment.End)) { buttons() }
        }
        return
    }
    Row(announced.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(b.text, color = color, fontSize = 12.sp, maxLines = b.maxLines, overflow = overflow, modifier = Modifier.weight(1f))
        buttons()
    }
}

/** With more buttons beside it, a phone leaves the text no room. */
private const val BUTTONS_BESIDE = 2
