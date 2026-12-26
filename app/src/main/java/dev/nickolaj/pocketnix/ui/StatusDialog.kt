package dev.nickolaj.pocketnix.ui

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.nickolaj.pocketnix.ENGINE_LABELS
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.CopyButton
import dev.nickolaj.pocketnix.engine.Launched
import kotlinx.coroutines.delay

/** What the status sheet says of the active guest, gathered so [statusDetails] needs no Android. */
internal data class StatusFacts(
    val guest: GuestRecord,
    val status: GuestStatus,
    val engineId: String,
    val link: ControlChannel.Link,
    /** A local guest's memory and vCPU knobs; null for a remote. */
    val memoryMb: Int? = null,
    val cpus: Int? = null,
    /** What the engine launched with, null before a launch or for a remote. */
    val launched: Launched? = null,
    /** How long the agent has answered, null while it doesn't. */
    val agentUpMs: Long? = null
)

/** The sheet's rows, label to value, in order; a fact that doesn't apply has no row. */
internal fun statusDetails(f: StatusFacts): List<Pair<String, String>> = buildList {
    val local = f.guest is GuestRecord.Local
    add("Guest" to f.guest.name)
    add("Where" to where(f.guest, f.engineId))
    add("State" to statusText(f.status))
    add(
        "Agent" to when (val link = f.link) {
            is ControlChannel.Link.Up -> "connected, version ${link.agentVersion}"
            is ControlChannel.Link.Refused -> "refused: ${link.reason}"
            ControlChannel.Link.Down -> "not connected"
        }
    )
    f.agentUpMs?.let { add("Up for" to duration(it)) }
    if (local) {
        f.memoryMb?.let { mb -> add("Memory" to "$mb MB") }
        f.cpus?.let { add("vCPUs" to if (it == 1) "1" else "one per phone core") }
        f.launched?.let { add("GPU" to it.gpu) }
    }
}

private fun where(guest: GuestRecord, engineId: String): String = when (guest) {
    is GuestRecord.Local -> "this phone, under ${ENGINE_LABELS[engineId] ?: engineId}"

    is GuestRecord.Remote -> {
        val user = guest.user.takeIf { it.isNotEmpty() }?.let { "$it@" }.orEmpty()
        val via = if (guest.transport == GuestRecord.Transport.SSH) "ssh" else "tcp"
        "$user${guest.host}:${guest.port} over $via"
    }
}

/** [ms] as hours and minutes, or minutes and seconds under an hour. */
internal fun duration(ms: Long): String {
    val s = ms / 1000
    val h = s / 3600
    val m = s % 3600 / 60
    return if (h > 0) "${h}h ${m}m" else "${m}m ${s % 60}s"
}

/** [statusDetails] as plain lines, for a bug report. */
internal fun statusReport(rows: List<Pair<String, String>>): String = rows.joinToString("\n") { (k, v) -> "$k: $v" }

/**
 * The active guest's state in full: [facts] is read every second while it shows. [showConsole] is null for an
 * engine without a console.
 */
@Composable
internal fun StatusDialog(facts: () -> StatusFacts, showConsole: (() -> Unit)?, onDismiss: () -> Unit) {
    var tick by remember { mutableLongStateOf(0L) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1000)
            tick++
        }
    }
    // Read during composition: a throw here would kill the app and the VM.
    val rows = remember(tick) { guard("reading the status", emptyList()) { statusDetails(facts()) } }
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Status") },
        text = {
            SelectionContainer {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    for ((label, value) in rows) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(label, Modifier.width(72.dp), style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
                            Text(value, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
        dismissButton = {
            Row {
                showConsole?.let { show ->
                    TextButton(onClick = {
                        onDismiss()
                        show()
                    }) { Text("Console") }
                }
                CopyButton("Copy") {
                    context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("pocketnix status", statusReport(rows)))
                }
            }
        }
    )
}
