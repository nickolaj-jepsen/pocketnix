package dev.nickolaj.pocketnix.managed

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.nickolaj.pocketnix.agent.Generation
import dev.nickolaj.pocketnix.agent.GuestStorage
import dev.nickolaj.pocketnix.agent.HostState
import dev.nickolaj.pocketnix.agent.Updates
import dev.nickolaj.pocketnix.core.featureHost
import dev.nickolaj.pocketnix.core.requireFeature
import dev.nickolaj.pocketnix.coreui.FullScreenSheet
import dev.nickolaj.pocketnix.coreui.PlanAsk
import dev.nickolaj.pocketnix.coreui.PlanAskDialog
import dev.nickolaj.pocketnix.coreui.SectionCard
import dev.nickolaj.pocketnix.coreui.megabytes
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The guest's updates and generations (docs/updates.md). [hostState] tells a
 * metered network, and [reboot] asks the guest to reboot.
 */
@Composable
fun UpdatesDialog(hostState: StateFlow<HostState?>, reboot: () -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val control = context.featureHost.control
    val updates by control.updates.collectAsState()
    val scope = rememberCoroutineScope()
    var refused by remember { mutableStateOf<String?>(null) }
    val host by hostState.collectAsState()
    var confirmingMetered by remember { mutableStateOf(false) }
    val config by control.config.collectAsState()
    val managed = config?.managedFlake != null
    val feature = context.requireFeature<ManagedFeature>()
    val ask = remember { PlanAsk() }
    PlanAskDialog(ask)
    // A desktop's `switch` changes generations without telling the agent.
    LaunchedEffect(Unit) { control.refreshUpdates() }
    var storage by remember { mutableStateOf<StorageUse?>(null) }
    // Read again as each operation ends: a reclaim, a prune and an update all change it.
    val idleOp = updates?.takeIf { !it.busy }?.op
    LaunchedEffect(idleOp) {
        if (idleOp == null) return@LaunchedEffect
        val guest = feature.storage()
        storage = StorageUse(withContext(Dispatchers.IO) { feature.phone.diskAllocated() }, guest)
    }

    fun send(type: String, generation: Int? = null) {
        scope.launch { refused = feature.updateRequest(type, generation) }
    }

    // A managed guest checks against this app's release, and asks before compiling on the phone.
    fun update() {
        scope.launch { refused = if (managed) feature.update(ask::ask) else feature.updateRequest("update-apply") }
    }

    FullScreenSheet("System", onDismiss, dismissLabel = "Close") {
        val u = updates
        if (u == null) {
            Column(Modifier.weight(1f).padding(16.dp)) {
                Text("The agent isn't connected.", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            val metered = host?.metered == true
            UpdatesBody(
                u = u,
                refused = refused,
                storage = storage,
                metered = metered,
                confirmingMetered = confirmingMetered,
                onCheck = { scope.launch { refused = feature.updateRequest("update-check", pin = if (managed) feature.release.pin else null) } },
                onUpdate = {
                    if (metered && !confirmingMetered) {
                        confirmingMetered = true
                    } else {
                        confirmingMetered = false
                        update()
                    }
                },
                onCancel = { send("update-cancel") },
                onSwitch = { send("switch-generation", it) },
                onReclaim = { send("reclaim") },
                onReboot = reboot,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun UpdatesBody(
    u: Updates,
    refused: String?,
    storage: StorageUse?,
    metered: Boolean,
    confirmingMetered: Boolean,
    onCheck: () -> Unit,
    onUpdate: () -> Unit,
    onCancel: () -> Unit,
    onSwitch: (Int) -> Unit,
    onReclaim: () -> Unit,
    onReboot: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    Column(modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        SectionCard {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(updateStatus(u), style = MaterialTheme.typography.bodyLarge)
                if (u.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                refused?.let {
                    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(10.dp), color = colors.errorContainer) {
                        Text(it, Modifier.padding(10.dp), style = MaterialTheme.typography.bodySmall, color = colors.onErrorContainer)
                    }
                }
                u.error?.takeIf { !u.busy && u.blocked == null }?.let {
                    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(10.dp), color = colors.errorContainer) {
                        Text("Failed: $it", Modifier.padding(10.dp), style = MaterialTheme.typography.bodySmall, color = colors.onErrorContainer)
                    }
                }
                u.blocked?.takeIf { !u.busy }?.let {
                    Text(
                        "Stopped before compiling on the phone: ${it.builds.joinToString(", ")}. Update asks again.",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant
                    )
                }
                u.plan?.takeIf { u.available != null && !u.busy }?.let { p ->
                    Text(
                        listOfNotNull(
                            "Downloads ${megabytes(p.download)}.".takeIf { p.download > 0 },
                            "Compiles on the phone: ${p.builds.joinToString(", ")}.".takeIf { p.builds.isNotEmpty() }
                        ).joinToString(" ").ifEmpty { "Nothing to download or compile." },
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant
                    )
                }
                if (u.sources.isNotEmpty()) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(enabled = !u.busy, onClick = onUpdate) {
                            Text(if (metered && confirmingMetered) "Metered: update?" else "Update")
                        }
                        OutlinedButton(enabled = !u.busy, onClick = onCheck) { Text("Check") }
                        // A check or download can hang on a build host that went away; a switch must finish.
                        if (u.busy && u.state != "switching") {
                            TextButton(onClick = onCancel, colors = ButtonDefaults.textButtonColors(contentColor = colors.error)) {
                                Text("Cancel")
                            }
                        }
                    }
                }
                if (u.rebootPending) {
                    HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.45f))
                    // A reboot ends every tab: the first tap only asks.
                    var confirmingReboot by remember { mutableStateOf(false) }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            if (confirmingReboot) "Reboot now? Every tab ends." else "Running a generation it didn't boot; a reboot boots it fully.",
                            Modifier.weight(1f),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant
                        )
                        TextButton(
                            enabled = !u.busy,
                            onClick = { if (confirmingReboot) onReboot() else confirmingReboot = true },
                            colors = if (confirmingReboot) ButtonDefaults.textButtonColors(contentColor = colors.error) else ButtonDefaults.textButtonColors()
                        ) { Text(if (confirmingReboot) "Confirm" else "Reboot") }
                    }
                }
                if (u.log.isNotEmpty() && (u.busy || u.error != null)) {
                    Text(
                        u.log.takeLast(12).joinToString("\n"),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        lineHeight = 14.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(colors.surfaceContainerHigh, RoundedCornerShape(10.dp))
                            .padding(10.dp)
                    )
                }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Storage", style = MaterialTheme.typography.titleSmall, color = colors.primary, modifier = Modifier.padding(horizontal = 4.dp))
            SectionCard {
                Row(
                    Modifier.fillMaxWidth().padding(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(storage?.let(::storageText) ?: "…", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    OutlinedButton(enabled = !u.busy, onClick = onReclaim) { Text("Reclaim") }
                }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Generations", style = MaterialTheme.typography.titleSmall, color = colors.primary, modifier = Modifier.padding(horizontal = 4.dp))
            SectionCard {
                // A switch is a rollback: the first tap only asks.
                var confirming by remember { mutableStateOf<Int?>(null) }
                u.generations.forEachIndexed { idx, g ->
                    if (idx > 0) HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = colors.outlineVariant.copy(alpha = 0.45f))
                    GenerationRow(g, enabled = !u.busy && !g.current, confirming = confirming == g.number) {
                        if (confirming == g.number) {
                            confirming = null
                            onSwitch(g.number)
                        } else {
                            confirming = g.number
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GenerationRow(g: Generation, enabled: Boolean, confirming: Boolean, onSwitch: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("#${g.number}", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                if (g.current) StatusBadge("current", colors.secondaryContainer, colors.onSecondaryContainer)
                if (g.booted) StatusBadge("booted", colors.surfaceContainerHighest, colors.onSurfaceVariant)
            }
            Text(
                listOfNotNull(g.label, DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(g.date * 1000))).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (!g.current) {
            OutlinedButton(
                enabled = enabled,
                onClick = onSwitch,
                colors = if (confirming) ButtonDefaults.outlinedButtonColors(contentColor = colors.error) else ButtonDefaults.outlinedButtonColors()
            ) { Text(if (confirming) "Confirm" else "Switch") }
        }
    }
}

@Composable
private fun StatusBadge(label: String, container: androidx.compose.ui.graphics.Color, content: androidx.compose.ui.graphics.Color) {
    Surface(shape = RoundedCornerShape(6.dp), color = container) {
        Text(label, Modifier.padding(horizontal = 6.dp, vertical = 2.dp), style = MaterialTheme.typography.labelSmall, color = content)
    }
}

/** What the disk takes of the phone ([phone], bytes), and the guest's own view of it when the agent answered. */
private data class StorageUse(val phone: Long, val guest: GuestStorage?)

private fun storageText(s: StorageUse): String {
    val phone = "Takes ${megabytes(s.phone)} of the phone."
    val g = s.guest ?: return phone
    return "$phone The guest uses ${megabytes(g.used)} and has room for ${megabytes(g.available)} more."
}
