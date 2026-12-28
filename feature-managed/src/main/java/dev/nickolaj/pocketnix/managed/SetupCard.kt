package dev.nickolaj.pocketnix.managed

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.nickolaj.pocketnix.core.guestLifecycle
import dev.nickolaj.pocketnix.core.requireFeature
import dev.nickolaj.pocketnix.coreui.megabytes

/** The free space a managed guest is set up in, in GB: it builds its own systems, so its store needs room past the base image. */
private const val SETUP_ROOM_GB = 8

/**
 * First run without a disk: who the user is and what the guest runs, then
 * the release's base image becomes the disk and the VM boots, if by then
 * nothing else is missing. The guest's first rebuild applies the rest.
 * [onConnect] is the other way in: a machine that already runs the agent.
 * [emulatedNote] is what someone about to wait on an emulated guest should know.
 */
@Composable
fun SetupCard(onConnect: () -> Unit, modifier: Modifier = Modifier, emulatedNote: String? = null) {
    val context = LocalContext.current
    val guest = context.guestLifecycle
    val managed = context.requireFeature<ManagedFeature>()
    val setup by managed.setup.collectAsState()
    var user by rememberSaveable { mutableStateOf("") }
    var services by rememberSaveable { mutableStateOf(setOf("ssh")) }
    val freeGb = remember { managed.phone.freeGb() }
    val userError = if (user.isEmpty() || Selections.USER_NAME.matches(user)) null else "Lowercase letters, digits, - and _"
    val noRoom = freeGb < SETUP_ROOM_GB
    val working = setup is ManagedFeature.Setup.Working
    val colors = MaterialTheme.colorScheme
    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Set up NixOS", style = MaterialTheme.typography.titleMedium)
        Text(
            "pocketnix downloads a NixOS image, then the guest configures itself. You can change all of it later under Configure.",
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant
        )
        if (emulatedNote != null) Text(emulatedNote, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        OutlinedTextField(
            user,
            { user = it.lowercase().take(32) },
            label = { Text("User name") },
            singleLine = true,
            enabled = !working,
            isError = userError != null,
            supportingText = userError?.let { { Text(it) } },
            modifier = Modifier.fillMaxWidth()
        )
        for (s in SERVICES) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(s.label, style = MaterialTheme.typography.bodyLarge)
                    Text(s.detail, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
                Switch(s.id in services, { on -> services = if (on) services + s.id else services - s.id }, enabled = !working)
            }
        }
        if (noRoom) {
            Text("Not enough free space: needs ${SETUP_ROOM_GB} GB, the phone has $freeGb GB", style = MaterialTheme.typography.bodySmall, color = colors.error)
        }
        when (val s = setup) {
            is ManagedFeature.Setup.Working -> {
                val what = if (s.unpacking) "Unpacking" else "Downloading"
                Text(if (s.total > 0) "$what: ${megabytes(s.done)} of ${megabytes(s.total)}" else "$what…", style = MaterialTheme.typography.bodyMedium)
                if (s.total > 0) LinearProgressIndicator(progress = { s.done.toFloat() / s.total }, modifier = Modifier.fillMaxWidth())
            }

            is ManagedFeature.Setup.Failed -> Text("Failed: ${s.message}", style = MaterialTheme.typography.bodySmall, color = colors.error)

            ManagedFeature.Setup.Idle -> {}
        }
        Button(
            enabled = !working && user.isNotEmpty() && userError == null && !noRoom,
            onClick = {
                // Asked when the download ends: the permissions may have come meanwhile.
                managed.install(Selections.forNewGuest(user, services)) { guest.startIfReady() }
            }
        ) { Text(if (setup is ManagedFeature.Setup.Failed) "Try again" else "Download and set up") }
        // `provision` is adb and AVF's grants, which a phone without AVF needn't have.
        if (emulatedNote == null) {
            Text(
                "Or bring your own NixOS flake from a computer: `pocketnix provision --image …` (see the docs).",
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant
            )
        }
        TextButton(onClick = onConnect, enabled = !working) { Text("Or connect to a machine") }
    }
}
