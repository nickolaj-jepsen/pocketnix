package dev.nickolaj.pocketnix.managed

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.nickolaj.pocketnix.agent.HostState
import dev.nickolaj.pocketnix.core.featureHost
import dev.nickolaj.pocketnix.core.requireFeature
import dev.nickolaj.pocketnix.coreui.FullScreenSheet
import kotlinx.coroutines.flow.StateFlow

/** A managed guest's packages, service switches and user. [hostState] tells a metered network. */
@Composable
fun ManagedDialog(hostState: StateFlow<HostState?>, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val managed = context.requireFeature<ManagedFeature>()
    val updates by context.featureHost.control.updates.collectAsState()
    val working by managed.working.collectAsState()
    val failures by managed.failures.collectAsState()
    val choices by managed.choices.collectAsState()
    val host by hostState.collectAsState()
    val saved = choices.selections ?: Selections("", emptySet())
    var user by remember { mutableStateOf(saved.user) }
    var services by remember { mutableStateOf(saved.services) }
    var asking by remember { mutableStateOf<Asking?>(null) }
    val u = updates
    val busy = working != null || u?.busy == true
    val status = u?.takeIf { busy }?.let { updateStatus(it, working) }
    val userError = if (Selections.USER_NAME.matches(user)) null else USER_NAME_RULE
    val wanted = saved.copy(user = user, services = services)
    val colors = MaterialTheme.colorScheme

    SheetQuestions(managed, asking) { asking = null }
    FullScreenSheet(CONFIGURE, onDismiss, dismissLabel = "Close") {
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // The search at the top, so that its results have the room above the keyboard.
            SheetSection("Packages", "Added and removed at once, for your user.") {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    PackageSearch(managed, enabled = !busy, have = choices.packages) {
                        status?.takeIf { working != Work.CHOICES }?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = colors.primary) }
                        failures[Work.PACKAGES]?.let { ErrorBox(notDone(Work.PACKAGES, it)) }
                    }
                    for (p in choices.packages.sorted()) {
                        HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.45f))
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(p, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                            // One the last connect stopped short of building.
                            if (u != null && p !in u.packages) TextButton(enabled = !busy, onClick = { managed.startAdd(p) }) { Text("Add") }
                            TextButton(
                                enabled = !busy,
                                colors = ButtonDefaults.textButtonColors(contentColor = colors.error),
                                onClick = { managed.startRemove(p) }
                            ) { Text("Remove") }
                        }
                    }
                }
            }

            SheetSection("Services and user name", "Changed with Apply, which takes a few minutes.") {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    ServiceSwitches(services) { services = it }
                    OutlinedTextField(
                        user,
                        { user = it.lowercase().take(32) },
                        label = { Text("User name") },
                        singleLine = true,
                        isError = userError != null,
                        supportingText = { Text(userError ?: "A new name makes a new user; the old one's home stays.") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (status != null && working == Work.CHOICES) {
                        Text(status, style = MaterialTheme.typography.bodyMedium, color = colors.primary)
                    } else if (choices.waiting) {
                        Text("Your last change isn't applied yet.", style = MaterialTheme.typography.bodyMedium)
                        val why = failures[Work.CHOICES]
                        val blocked = u?.blocked
                        if (why != null && blocked != null) {
                            Text("It would compile on the phone: ${blocked.builds.joinToString(", ")}. Apply asks before it does.", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        } else if (why != null) {
                            ErrorBox(why)
                        }
                    }
                    Button(
                        enabled = !busy && userError == null && (wanted != saved || choices.waiting),
                        onClick = {
                            val question = applyQuestion(saved, wanted, metered = host?.metered == true)
                            if (question == null) managed.startRebuild(wanted) else asking = Asking(question, "Apply") { managed.startRebuild(wanted) }
                        }
                    ) { Text("Apply") }
                }
            }
        }
    }
}

/** A search of the release's package index, which adds those not in [have], with [status] above its results. */
@Composable
private fun PackageSearch(managed: ManagedFeature, enabled: Boolean, have: Set<String>, status: @Composable () -> Unit) {
    var query by remember { mutableStateOf("") }
    var all by remember { mutableStateOf<List<Package>?>(null) }
    var failed by remember { mutableStateOf<String?>(null) }
    val colors = MaterialTheme.colorScheme
    LaunchedEffect(query.isNotBlank()) {
        if (query.isNotBlank() && all == null) {
            runCatching { managed.index.packages() }
                .onSuccess { all = it }
                .onFailure { failed = "The package list didn't download: ${it.message}" }
        }
    }
    OutlinedTextField(query, { query = it }, label = { Text("Find a package") }, singleLine = true, modifier = Modifier.fillMaxWidth())
    status()
    failed?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.error) }
    val list = all
    if (query.isNotBlank() && list == null && failed == null) {
        Text("Loading the package list…", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
    }
    val results = remember(list, query) { list?.let { PackageIndex.search(it, query) }.orEmpty() }
    if (query.isNotBlank() && list != null && results.isEmpty()) {
        Text("No packages match.", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
    }
    for (p in results) {
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("${p.attr} ${p.version}", style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (p.description.isNotEmpty()) {
                    Text(p.description, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            val added = p.attr in have
            TextButton(enabled = enabled && !added, onClick = { managed.startAdd(p.attr) }) { Text(if (added) "Added" else "Add") }
        }
    }
}
