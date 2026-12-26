package dev.nickolaj.pocketnix.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.nickolaj.pocketnix.core.Banner
import dev.nickolaj.pocketnix.core.BannerTone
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
internal fun BannerLine(b: Banner, elevation: Dp = 0.dp) {
    val colors = MaterialTheme.colorScheme
    val (container, content, actionColor) = when (b.tone) {
        BannerTone.ERROR -> Triple(colors.errorContainer, colors.onErrorContainer, colors.onErrorContainer)
        BannerTone.ACCENT -> Triple(colors.secondaryContainer, colors.onSecondaryContainer, colors.onSecondaryContainer)
        BannerTone.NEUTRAL -> Triple(colors.surfaceContainerHighest, colors.onSurface, colors.primary)
    }
    val overflow = if (b.maxLines == Int.MAX_VALUE) TextOverflow.Clip else TextOverflow.Ellipsis
    val announced = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
    Surface(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = container,
        contentColor = content,
        shadowElevation = elevation
    ) {
        val textStyle = MaterialTheme.typography.bodySmall
        if (b.actions.isEmpty()) {
            Text(b.text, style = textStyle, maxLines = b.maxLines, overflow = overflow, modifier = announced.padding(horizontal = 14.dp, vertical = 10.dp))
            return@Surface
        }
        val btnColors = ButtonDefaults.textButtonColors(contentColor = actionColor)
        val buttons: @Composable () -> Unit = { for (a in b.actions) TextButton(onClick = { guard(a.label) { a.run() } }, colors = btnColors) { Text(a.label) } }
        if (b.actions.size > BUTTONS_BESIDE) {
            Column(announced.fillMaxWidth().padding(start = 14.dp, end = 8.dp, top = 10.dp, bottom = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(b.text, style = textStyle, maxLines = b.maxLines, overflow = overflow, modifier = Modifier.padding(end = 6.dp))
                FlowRow(Modifier.align(Alignment.End)) { buttons() }
            }
            return@Surface
        }
        Row(announced.fillMaxWidth().padding(start = 14.dp, end = 6.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(b.text, style = textStyle, maxLines = b.maxLines, overflow = overflow, modifier = Modifier.weight(1f).padding(vertical = 6.dp))
            buttons()
        }
    }
}

/** With more buttons beside it, a phone leaves the text no room. */
private const val BUTTONS_BESIDE = 2
