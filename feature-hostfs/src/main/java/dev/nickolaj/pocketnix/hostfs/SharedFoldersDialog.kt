package dev.nickolaj.pocketnix.hostfs

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.nickolaj.pocketnix.core.requireFeature
import dev.nickolaj.pocketnix.coreui.FullScreenSheet
import dev.nickolaj.pocketnix.coreui.SectionCard

/**
 * The Android folders mounted on [host], the active guest by its name. Changes reach a running guest at once. Where they are is the
 * default of `pocketnix.guest.hostFolders.mountPoint`: the agent doesn't tell of another.
 */
@Composable
fun SharedFoldersDialog(host: String, onDismiss: () -> Unit) {
    val feature = LocalContext.current.requireFeature<HostFsFeature>()
    val store = feature.store
    val folders by store.folders.collectAsState()
    val readOnly = remember(folders) { folders.filter(store::readOnly) }
    val agentError by feature.links.error.collectAsState()
    var picked by remember { mutableStateOf<Uri?>(null) }
    var renaming by remember { mutableStateOf<SharedFolder?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri -> picked = uri }
    val colors = MaterialTheme.colorScheme

    FullScreenSheet("Shared folders", onDismiss) {
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (folders.isEmpty()) {
                SectionCard {
                    Text(
                        "None yet. A shared folder appears on $host as ~/Android/<name>.",
                        Modifier.padding(16.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant
                    )
                }
            }
            for (f in folders) {
                SectionCard {
                    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp)) {
                        Text(f.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
                        Text(SharedFolders.location(f.uri), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    }
                    WritableRow(host, f, granted = f !in readOnly) { store.update(f, writable = it) }
                    HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = colors.outlineVariant.copy(alpha = 0.45f))
                    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = { renaming = f }) { Text("Rename") }
                        TextButton(
                            onClick = { store.remove(f) },
                            colors = ButtonDefaults.textButtonColors(contentColor = colors.error)
                        ) { Text("Stop sharing") }
                    }
                }
            }
            (failure ?: agentError)?.let {
                Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp), color = colors.errorContainer) {
                    Text(it, Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium, color = colors.onErrorContainer)
                }
            }
            Button(onClick = { pick.launch(null) }) { Text("Share a folder") }
        }
    }

    picked?.let { uri ->
        NameDialog(store, host, SharedFolders.defaultName(uri), null, onDismiss = { picked = null }) { name ->
            failure = runCatching { store.add(uri, name) }.exceptionOrNull()?.let { "Couldn't keep access to that folder: ${it.message}" }
            picked = null
        }
    }
    renaming?.let { f ->
        NameDialog(store, host, f.name, f.name, onDismiss = { renaming = null }) { name ->
            store.update(f, name = name)
            renaming = null
        }
    }
}

/** The switch for whether [host] may write to [folder], which only a folder [granted] for writing has a use for. */
@Composable
private fun WritableRow(host: String, folder: SharedFolder, granted: Boolean, onChange: (Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .toggleable(folder.writable, enabled = granted, role = Role.Switch, onValueChange = onChange)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text("Let $host change files", style = MaterialTheme.typography.bodyMedium, color = if (granted) colors.onSurface else colors.onSurfaceVariant)
            if (!granted) Text("Android gave read access only", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        Switch(folder.writable, onCheckedChange = null, enabled = granted)
    }
}

@Composable
private fun NameDialog(store: FolderStore, host: String, initial: String, except: String?, onDismiss: () -> Unit, onDone: (String) -> Unit) {
    var name by remember { mutableStateOf(initial) }
    val problem = store.problem(name.trim(), except)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Name on $host") },
        text = {
            OutlinedTextField(
                name,
                { name = it },
                singleLine = true,
                isError = problem != null,
                supportingText = problem?.let { { Text(it) } },
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = { TextButton(enabled = problem == null, onClick = { onDone(name.trim()) }) { Text("OK") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
