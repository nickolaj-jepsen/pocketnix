package dev.nickolaj.pocketnix.managed

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.nickolaj.pocketnix.core.START_GUIDE_URL
import dev.nickolaj.pocketnix.core.guestLifecycle
import dev.nickolaj.pocketnix.core.requireFeature
import dev.nickolaj.pocketnix.coreui.megabytes

/** The free space a managed guest is set up in, in GB: it builds its own systems, so its store needs room past the base image. */
private const val SETUP_ROOM_GB = 8

/** The user name the form starts with, for who has no other in mind. */
private const val FIRST_USER = "nixos"

/** What the setup waits for before it can begin, or null. */
internal fun setupWaits(user: String, freeGb: Int): String? = when {
    user.isEmpty() -> "Waits for a user name."
    !Selections.USER_NAME.matches(user) -> "Waits for a valid user name."
    freeGb < SETUP_ROOM_GB -> "Waits for more free space: needs $SETUP_ROOM_GB GB, the phone has $freeGb GB."
    else -> null
}

/**
 * First run without a disk: who the user is and what the guest runs, then
 * the release's base image becomes the disk and the VM boots, if by then
 * nothing else is missing. The guest's first rebuild applies the rest.
 * [emulatedNote] is what someone about to wait on an emulated guest should know.
 */
@Composable
fun SetupCard(modifier: Modifier = Modifier, emulatedNote: String? = null) {
    val context = LocalContext.current
    val guest = context.guestLifecycle
    val managed = context.requireFeature<ManagedFeature>()
    val setup by managed.setup.collectAsState()
    var user by rememberSaveable { mutableStateOf(FIRST_USER) }
    var services by rememberSaveable { mutableStateOf(emptySet<String>()) }
    var freeGb by remember { mutableIntStateOf(managed.phone.freeGb()) }
    // Someone may have been away to make room.
    LifecycleResumeEffect(managed) {
        freeGb = managed.phone.freeGb()
        onPauseOrDispose {}
    }
    val userError = if (user.isEmpty() || Selections.USER_NAME.matches(user)) null else USER_NAME_RULE
    val waits = setupWaits(user, freeGb)
    val working = setup is ManagedFeature.Setup.Working
    val colors = MaterialTheme.colorScheme
    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            "pocketnix downloads a NixOS image, then the VM configures itself. You can change all of it later under $CONFIGURE.",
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
        ServiceSwitches(services, enabled = !working) { services = it }
        when (val s = setup) {
            is ManagedFeature.Setup.Working -> {
                val what = if (s.unpacking) "Unpacking" else "Downloading"
                Text(if (s.total > 0) "$what: ${megabytes(s.done)} of ${megabytes(s.total)}" else "$what…", style = MaterialTheme.typography.bodyMedium)
                if (s.total > 0) LinearProgressIndicator(progress = { s.done.toFloat() / s.total }, modifier = Modifier.fillMaxWidth())
            }

            is ManagedFeature.Setup.Failed -> Text("Failed: ${s.message}", style = MaterialTheme.typography.bodySmall, color = colors.error)

            ManagedFeature.Setup.Idle -> {}
        }
        if (waits != null && !working) Text(waits, style = MaterialTheme.typography.bodySmall, color = colors.error)
        Button(
            enabled = !working && waits == null,
            onClick = {
                // Asked when the download ends: the permissions may have come meanwhile.
                managed.install(Selections.forNewGuest(user, services)) { guest.startIfReady() }
            }
        ) { Text(if (setup is ManagedFeature.Setup.Failed) "Try again" else "Download and set up") }
        // `provision` is adb and AVF's grants, which a phone without AVF needn't have.
        if (emulatedNote == null) {
            Text(
                buildAnnotatedString {
                    append("Or bring your own NixOS flake from a computer, as the ")
                    // Without an app to open it, a tap does nothing.
                    withLink(LinkAnnotation.Url(START_GUIDE_URL, TextLinkStyles(SpanStyle(color = colors.primary, textDecoration = TextDecoration.Underline)))) { append("guide") }
                    append(" says: pocketnix provision --image …")
                },
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant
            )
        }
    }
}
