package dev.nickolaj.pocketnix.managed

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.nickolaj.pocketnix.agent.Generation
import dev.nickolaj.pocketnix.agent.GuestStorage
import dev.nickolaj.pocketnix.agent.HostState
import dev.nickolaj.pocketnix.agent.Updates
import dev.nickolaj.pocketnix.core.featureHost
import dev.nickolaj.pocketnix.core.requireFeature
import dev.nickolaj.pocketnix.coreui.PlanAsk
import dev.nickolaj.pocketnix.coreui.PlanAskDialog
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

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("System") },
        text = {
            val u = updates
            if (u == null) {
                Text("The agent isn't connected.")
            } else {
                UpdatesBody(u, refused, storage, onSwitch = { send("switch-generation", it) }, onReclaim = { send("reclaim") }, onReboot = reboot)
            }
        },
        confirmButton = {
            val u = updates
            if (u != null && u.sources.isNotEmpty()) {
                Row {
                    // A check or download can hang on a build host that went away; a switch must finish.
                    if (u.busy && u.state != "switching") TextButton(onClick = { send("update-cancel") }) { Text("Cancel") }
                    TextButton(enabled = !u.busy, onClick = { scope.launch { refused = feature.updateRequest("update-check", pin = if (managed) feature.release.pin else null) } }) {
                        Text("Check")
                    }
                    // A system's closure can be gigabytes: on a metered network the first tap only asks.
                    val metered = host?.metered == true
                    Button(enabled = !u.busy, onClick = {
                        if (metered && !confirmingMetered) {
                            confirmingMetered = true
                        } else {
                            confirmingMetered = false
                            update()
                        }
                    }) { Text(if (metered && confirmingMetered) "Metered: update?" else "Update") }
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Close") } }
    )
}

@Composable
private fun UpdatesBody(u: Updates, refused: String?, storage: StorageUse?, onSwitch: (Int) -> Unit, onReclaim: () -> Unit, onReboot: () -> Unit) {
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(updateStatus(u), style = MaterialTheme.typography.bodyMedium)
        refused?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        u.error?.takeIf { !u.busy && u.blocked == null }?.let { Text("Failed: $it", color = MaterialTheme.colorScheme.error) }
        u.blocked?.takeIf { !u.busy }?.let { Text("Stopped before compiling on the phone: ${it.builds.joinToString(", ")}. Update asks again.") }
        u.plan?.takeIf { u.available != null && !u.busy }?.let { p ->
            Text(
                listOfNotNull(
                    "Downloads ${megabytes(p.download)}.".takeIf { p.download > 0 },
                    "Compiles on the phone: ${p.builds.joinToString(", ")}.".takeIf { p.builds.isNotEmpty() }
                ).joinToString(" ").ifEmpty { "Nothing to download or compile." },
                fontSize = 13.sp
            )
        }
        if (u.rebootPending) {
            // A reboot ends every tab: the first tap only asks.
            var confirmingReboot by remember { mutableStateOf(false) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (confirmingReboot) "Reboot now? Every tab ends." else "Running a generation it didn't boot; a reboot boots it fully.",
                    Modifier.weight(1f),
                    fontSize = 13.sp
                )
                TextButton(onClick = { if (confirmingReboot) onReboot() else confirmingReboot = true }) {
                    Text(if (confirmingReboot) "Confirm" else "Reboot")
                }
            }
        }
        if (u.log.isNotEmpty() && (u.busy || u.error != null)) {
            Text(
                u.log.takeLast(12).joinToString("\n"),
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                lineHeight = 12.sp,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(4.dp))
                    .padding(6.dp)
            )
        }
        Text("Storage", style = MaterialTheme.typography.titleSmall)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(storage?.let(::storageText) ?: "…", Modifier.weight(1f), fontSize = 13.sp)
            OutlinedButton(enabled = !u.busy, onClick = onReclaim) { Text("Reclaim") }
        }
        Text("Generations", style = MaterialTheme.typography.titleSmall)
        // A switch is a rollback: the first tap only asks.
        var confirming by remember { mutableStateOf<Int?>(null) }
        for (g in u.generations) {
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

@Composable
private fun GenerationRow(g: Generation, enabled: Boolean, confirming: Boolean, onSwitch: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            val marks = listOfNotNull("current".takeIf { g.current }, "booted".takeIf { g.booted }).joinToString(", ")
            Text("${g.number}" + if (marks.isEmpty()) "" else "  ($marks)", style = MaterialTheme.typography.bodyMedium)
            Text(
                listOfNotNull(g.label, DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(g.date * 1000))).joinToString(" · "),
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (!g.current) OutlinedButton(enabled = enabled, onClick = onSwitch) { Text(if (confirming) "Confirm" else "Switch") }
    }
}

/** What the disk takes of the phone ([phone], bytes), and the guest's own view of it when the agent answered. */
private data class StorageUse(val phone: Long, val guest: GuestStorage?)

private fun storageText(s: StorageUse): String {
    val phone = "Takes ${megabytes(s.phone)} of the phone."
    val g = s.guest ?: return phone
    return "$phone The guest uses ${megabytes(g.used)} and has room for ${megabytes(g.available)} more."
}
