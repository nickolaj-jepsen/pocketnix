package dev.nickolaj.pocketnix.ui

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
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
import dev.nickolaj.pocketnix.ACTION_CONSOLE
import dev.nickolaj.pocketnix.ENGINE_LABELS
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.CopyButton
import dev.nickolaj.pocketnix.coreui.FullScreenSheet
import dev.nickolaj.pocketnix.engine.Launched
import kotlinx.coroutines.delay

/** What the details of a host are made of, gathered so [statusDetails] needs no Android. */
internal data class StatusFacts(
    val guest: GuestRecord,
    val status: GuestStatus,
    val engineId: String,
    val link: ControlChannel.Link,
    /** What the engine launched with, null before a launch or for a remote. */
    val launched: Launched? = null,
    /** How long the agent has answered, null while it doesn't. */
    val agentUpMs: Long? = null,
    /** [guest] with the address it is connected at. */
    val at: GuestRecord = guest
)

/** The sheet's rows, label to value, in order; a fact that doesn't apply has no row. */
internal fun statusDetails(f: StatusFacts): List<Pair<String, String>> = buildList {
    add("Host" to f.guest.name)
    add("Where" to where(f.at, f.engineId))
    add("State" to statusText(f.status, f.guest.name))
    f.status.failure?.cause?.let { add("Cause" to it) }
    add(
        "Agent" to when (val link = f.link) {
            is ControlChannel.Link.Up -> "connected, version ${link.agentVersion}"
            is ControlChannel.Link.Refused -> "refused: ${link.reason}"
            ControlChannel.Link.Down -> "not connected"
        }
    )
    f.agentUpMs?.let { add((if (f.status.boots) "Up for" else "Connected for") to duration(it)) }
    // A stopped VM runs with nothing, and its next start may get something else.
    f.launched?.takeUnless { f.status.phase == VmPhase.Stopped }?.let {
        add("Memory" to "${it.memoryMb} MB")
        add("Cores" to if (it.cpus == 0) "all of the phone's" else "${it.cpus}")
        add("GPU" to it.gpu)
    }
}

private fun where(guest: GuestRecord, engineId: String): String = when (guest) {
    is GuestRecord.Local -> "this phone, under ${ENGINE_LABELS[engineId] ?: engineId}"

    is GuestRecord.Remote -> {
        val via = if (guest.transport == GuestRecord.Transport.SSH) "ssh" else "tcp"
        "${addressOf(guest)} over $via"
    }
}

/** [ms] as hours and minutes, or minutes and seconds under an hour. */
internal fun duration(ms: Long): String {
    val s = ms / 1000
    val h = s / 3600
    val m = s % 3600 / 60
    return if (h > 0) "${h}h ${m}m" else "${m}m ${s % 60}s"
}

/** Rows as plain lines, for a bug report. */
internal fun statusReport(rows: List<Pair<String, String>>): String = rows.joinToString("\n") { (k, v) -> "$k: $v" }

/**
 * A host's state in full: [facts] is read every second while it shows. What Copy copies has the [versions] too.
 * [showConsole] is null for an engine without a console. [onBack] is as [FullScreenSheet] has it.
 */
@Composable
internal fun StatusDialog(facts: () -> StatusFacts, versions: List<Pair<String, String>>, showConsole: (() -> Unit)?, onDismiss: () -> Unit, onBack: (() -> Unit)?) {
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
    FullScreenSheet("Details", onDismiss, dismissLabel = "Close", onBack = onBack) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SelectionContainer {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    for ((label, value) in rows) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
                            Text(value, Modifier.weight(2f), style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CopyButton("Copy") {
                    context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("pocketnix status", statusReport(rows + versions)))
                }
                showConsole?.let { TextButton(onClick = it) { Text(ACTION_CONSOLE) } }
            }
        }
    }
}
