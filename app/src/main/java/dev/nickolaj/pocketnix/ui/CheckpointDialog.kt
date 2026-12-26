package dev.nickolaj.pocketnix.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.nickolaj.pocketnix.Checkpoints
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.coreui.megabytes
import dev.nickolaj.pocketnix.workText
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.flow.StateFlow

/** What the dialog says and offers. */
internal data class CheckpointText(
    val paragraphs: List<String>,
    /** Make checkpoint is there, and can be tapped with [canMake]. */
    val make: Boolean = false,
    val canMake: Boolean = false,
    /** Keep changes and Discard changes are there. */
    val decide: Boolean = false
)

/** The dialog on [state]. [room] is null until it's read, [up] says the VM is, and [blocked] why none can be made now. */
internal fun checkpointText(state: Checkpoints.State, room: Checkpoints.Room?, up: Boolean, blocked: String? = null, time: (Long) -> String = ::checkpointTime): CheckpointText {
    val taken = state.taken
    val work = state.work
    return when {
        work != null -> CheckpointText(listOf(workText(work)))

        taken != null -> CheckpointText(
            listOfNotNull(
                "Checkpoint from ${time(taken.at)}, takes ${megabytes(taken.allocated)}.",
                "Keep changes deletes it. Discard changes goes back to it.",
                "The VM shuts down to go back and starts again after it.".takeIf { up }
            ),
            decide = true
        )

        else -> CheckpointText(
            listOfNotNull(
                "A copy of the guest's disk, to go back to if what you try next goes wrong. It's on this phone and goes with the app's data, so it's no backup.",
                "The VM shuts down first and starts again after the copy, which can take minutes.".takeIf { up },
                room?.let { "Needs ${megabytes(it.needed)}, the phone has ${megabytes(it.free)} free." },
                "There isn't enough free space.".takeIf { room?.enough == false },
                blocked
            ),
            make = true,
            canMake = room?.enough == true && blocked == null
        )
    }
}

/** When a checkpoint was made, [at] ms since the epoch: the time, with the day unless that's today's. */
internal fun checkpointTime(at: Long): String = checkpointTime(at, System.currentTimeMillis(), ZoneId.systemDefault(), Locale.getDefault())

internal fun checkpointTime(at: Long, now: Long, zone: ZoneId, locale: Locale): String {
    val then = Instant.ofEpochMilli(at).atZone(zone)
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    return DateTimeFormatter.ofPattern(if (then.toLocalDate() == today) "HH:mm" else "d MMM HH:mm", locale).format(then)
}

/** Makes the checkpoint, or ends it: [onKeep] and [onDiscard] ask before they do. */
@Composable
internal fun CheckpointDialog(
    checkpoints: Checkpoints,
    vmState: StateFlow<VmState>,
    blocked: () -> String?,
    onKeep: () -> Unit,
    onDiscard: () -> Unit,
    onDismiss: () -> Unit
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
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Checkpoint") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (p in text.paragraphs) Text(p)
            }
        },
        confirmButton = {
            Row {
                if (text.make) {
                    TextButton(enabled = text.canMake, onClick = {
                        onDismiss()
                        checkpoints.take()
                    }) { Text("Make checkpoint") }
                }
                if (text.decide) {
                    TextButton(
                        onClick = {
                            onDismiss()
                            onDiscard()
                        },
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                    ) { Text("Discard changes") }
                    TextButton(onClick = {
                        onDismiss()
                        onKeep()
                    }) { Text("Keep changes") }
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Close") } }
    )
}
