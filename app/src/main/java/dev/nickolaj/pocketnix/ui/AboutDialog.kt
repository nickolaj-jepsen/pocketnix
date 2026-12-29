package dev.nickolaj.pocketnix.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import dev.nickolaj.pocketnix.core.AppInfo
import dev.nickolaj.pocketnix.core.GUIDE_URL
import dev.nickolaj.pocketnix.core.guard

/** The app's version, the way to its guide, and the licences of what it carries. */
@Composable
fun AboutDialog(app: AppInfo, onDismiss: () -> Unit) {
    var licences by remember { mutableStateOf(false) }
    val uri = LocalUriHandler.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("pocketnix") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(versionLine(app))
                Text("NixOS on this phone, as a virtual machine. Free software under the GPL, version 3 or later.")
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
        dismissButton = {
            TextButton(onClick = { guard("opening the guide") { uri.openUri(GUIDE_URL) } }) { Text("Guide") }
            TextButton(onClick = { licences = true }) { Text("Licences…") }
        }
    )
    if (licences) LicencesDialog { licences = false }
}

internal fun versionLine(app: AppInfo): String = "Version ${app.version}" + if (app.debug) ", a debug build" else ""
