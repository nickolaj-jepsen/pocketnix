package dev.nickolaj.pocketnix.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.nickolaj.pocketnix.Checkpoints
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.coreui.FullScreenSheet
import dev.nickolaj.pocketnix.coreui.megabytes
import dev.nickolaj.pocketnix.gui.Question
import dev.nickolaj.pocketnix.gui.closingWindows
import dev.nickolaj.pocketnix.workText
import java.io.IOException
import java.text.DateFormat
import java.time.Instant
import java.time.ZoneId
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.flow.StateFlow

/** What the dialog says and offers. */
internal data class CheckpointText(
    val paragraphs: List<String>,
    /** Make checkpoint is there, and can be tapped with [canMake]. */
    val make: Boolean = false,
    val canMake: Boolean = false,
    /** Restore… and Delete… are there. */
    val decide: Boolean = false
)

/** The dialog on [state]. [room] is null until it's read, [up] says the VM is, and [blocked] why none can be made now. */
internal fun checkpointText(state: Checkpoints.State, room: Checkpoints.Room?, up: Boolean, blocked: String? = null, time: (Long) -> String = ::checkpointTime): CheckpointText {
    val taken = state.taken
    val work = state.work
    return when {
        work != null -> CheckpointText(listOf(workText(work)))

        taken != null -> CheckpointText(listOf("Checkpoint from ${time(taken.at)}, takes ${megabytes(taken.allocated)}."), decide = true)

        else -> CheckpointText(
            listOfNotNull(
                "A copy of the VM's disk, to go back to if what you try next goes wrong. It's on this phone and goes with the app's data, so it's no backup.",
                "The VM shuts down first and starts again after the copy, which can take minutes. Every terminal ends.".takeIf { up },
                room?.let { "Needs ${megabytes(it.needed)}, the phone has ${megabytes(it.free)} free." },
                "There isn't enough free space.".takeIf { room?.enough == false },
                blocked
            ),
            make = true,
            canMake = room?.enough == true && blocked == null
        )
    }
}

/** Asks to go back to the checkpoint made [at], with what goes with it: the app's [choices], and what the VM has open if it's [up]. */
internal fun restoreQuestion(at: String, choices: Boolean, up: Boolean, windows: List<String>) = Question(
    "Restore the checkpoint from $at?",
    listOfNotNull(
        "The disk goes back to how it was then. Everything done in the VM since is lost, its files included.",
        "The services and packages you chose in the app go back too.".takeIf { choices },
        "The VM shuts down for it and starts again. Every terminal ends. ${closingWindows(windows)}".trim().takeIf { up }
    ).joinToString(" ")
)

/** When a checkpoint was made, [at] ms since the epoch: the time, with the date unless that's today's. */
internal fun checkpointTime(at: Long): String = checkpointTime(at, System.currentTimeMillis(), ZoneId.systemDefault(), Locale.getDefault())

internal fun checkpointTime(at: Long, now: Long, zone: ZoneId, locale: Locale): String {
    fun day(ms: Long) = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()
    // java.text's formats follow the phone's 24-hour setting, java.time's don't.
    val format = if (day(at) == day(now)) DateFormat.getTimeInstance(DateFormat.SHORT, locale) else DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, locale)
    format.timeZone = TimeZone.getTimeZone(zone)
    return format.format(Date(at))
}

/** Makes the checkpoint, or ends it: [onRestore] and [onDelete] ask before they do. [onBack] is as [FullScreenSheet] has it. */
@Composable
internal fun CheckpointDialog(
    checkpoints: Checkpoints,
    vmState: StateFlow<VmState>,
    blocked: () -> String?,
    onRestore: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
    onBack: (() -> Unit)?
) {
    val state by checkpoints.state.collectAsState()
    val vm by vmState.collectAsState()
    val room by produceState<Checkpoints.Room?>(null, state.taken, state.work == null) {
        value = try {
            checkpoints.room()
        } catch (_: IOException) {
            // Making one says why.
            null
        }
    }
    val text = checkpointText(state, room, vm.up(), blocked())
    FullScreenSheet("Checkpoint", onDismiss, dismissLabel = "Close", onBack = onBack) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            for (p in text.paragraphs) Text(p, style = MaterialTheme.typography.bodyLarge)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (text.make) {
                    Button(enabled = text.canMake, onClick = {
                        // How far it is, and the way to end it, stand over the shell.
                        onDismiss()
                        checkpoints.take()
                    }) { Text("Make checkpoint") }
                }
                if (text.decide) {
                    OutlinedButton(onClick = onDelete) { Text("Delete…") }
                    OutlinedButton(onClick = onRestore, colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Restore…") }
                }
            }
        }
    }
}
