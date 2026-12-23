package dev.nickolaj.pocketnix.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.nickolaj.pocketnix.core.Banner
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.MenuEntry
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.MenuAction
import dev.nickolaj.pocketnix.coreui.PagedMenu

/** The status bar's line for [status]. */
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
internal fun StatusBar(
    status: String,
    running: Boolean,
    /** The guest is another machine: Start and Stop make and end a connection. */
    connects: Boolean,
    canStart: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    /** The status line was tapped: it opens the state in full. */
    onStatus: () -> Unit,
    /** The buttons left of the ⋮ menu. */
    entries: List<MenuEntry>,
    /** The ⋮ menu is about to open. */
    onMenu: () -> Unit,
    /** The ⋮ menu, read when it opens. */
    menu: () -> List<MenuAction>
) {
    var menuOpen by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            status,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .clickable(onClickLabel = "Show details") { guard("opening the status", onStatus) }
                .padding(vertical = 8.dp)
                .semantics { liveRegion = LiveRegionMode.Polite }
        )
        for (e in entries) TextButton(onClick = { guard(e.label) { e.run() } }) { Text(e.label) }
        Box {
            // A TextButton tints its text with the accent; the menu glyph stays the text colour.
            TextButton(onClick = {
                onMenu()
                menuOpen = true
            }) { Text("⋮", color = MaterialTheme.colorScheme.onBackground, modifier = Modifier.semantics { contentDescription = "More options" }) }
            PagedMenu(menuOpen, onDismiss = { menuOpen = false }, items = menu)
        }
        if (running) {
            OutlinedButton(onClick = onStop) { Text(if (connects) "Disconnect" else "Stop") }
        } else {
            Button(onClick = onStart, enabled = canStart) { Text(if (connects) "Connect" else "Start") }
        }
    }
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
    Row(announced.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(b.text, color = color, fontSize = 12.sp, maxLines = b.maxLines, overflow = overflow, modifier = Modifier.weight(1f))
        for (a in b.actions) TextButton(onClick = { guard(a.label) { a.run() } }) { Text(a.label) }
    }
}
