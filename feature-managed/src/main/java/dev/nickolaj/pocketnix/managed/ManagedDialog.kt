package dev.nickolaj.pocketnix.managed

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.nickolaj.pocketnix.core.featureHost
import dev.nickolaj.pocketnix.core.requireFeature
import dev.nickolaj.pocketnix.coreui.FullScreenSheet
import dev.nickolaj.pocketnix.coreui.PlanAsk
import dev.nickolaj.pocketnix.coreui.PlanAskDialog
import dev.nickolaj.pocketnix.coreui.SectionCard
import kotlinx.coroutines.launch

/** A managed guest's configuration: the user, the service switches, kept generations and packages. */
@Composable
fun ManagedDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val managed = context.requireFeature<ManagedFeature>()
    val updates by context.featureHost.control.updates.collectAsState()
    val scope = rememberCoroutineScope()
    val ask = remember { PlanAsk() }
    val saved = remember { managed.store.selections ?: Selections("", emptySet()) }
    var user by remember { mutableStateOf(saved.user) }
    var services by remember { mutableStateOf(saved.services) }
    var keep by remember { mutableStateOf(saved.keepGenerations.toString()) }
    var packages by remember { mutableStateOf(managed.store.packages) }
    var message by remember { mutableStateOf<String?>(null) }
    val busy = updates?.busy == true
    val userError = if (Selections.USER_NAME.matches(user)) null else "Lowercase letters, digits, - and _"
    val wanted = Selections(user, services, keep.toIntOrNull() ?: 0)
    val colors = MaterialTheme.colorScheme

    PlanAskDialog(ask)
    FullScreenSheet("Configure", onDismiss, dismissLabel = "Close") {
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            SectionCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(
                        user,
                        { user = it.lowercase().take(32) },
                        label = { Text("User name") },
                        singleLine = true,
                        isError = userError != null,
                        supportingText = { Text(userError ?: "A new name makes a new user; the old one's home stays.") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    for (s in SERVICES) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Column(Modifier.weight(1f)) {
                                Text(s.label, style = MaterialTheme.typography.bodyLarge)
                                Text(s.detail, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                            }
                            Switch(s.id in services, { on -> services = if (on) services + s.id else services - s.id })
                        }
                    }
                    OutlinedTextField(
                        keep,
                        { v -> keep = v.filter(Char::isDigit).take(2) },
                        label = { Text("Older generations to keep") },
                        singleLine = true,
                        supportingText = { Text("Besides the running, the booted and the next to boot; the rest are deleted after each boot and each switch from the app.") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (busy) {
                        updates?.let {
                            Text(updateStatus(it), style = MaterialTheme.typography.bodyMedium, color = colors.primary)
                        }
                    }
                    message?.let {
                        Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp), color = colors.errorContainer) {
                            Text(it, Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium, color = colors.onErrorContainer)
                        }
                    }
                    Button(
                        enabled = !busy && userError == null,
                        onClick = {
                            message = null
                            scope.launch { message = managed.rebuild(wanted, ask::ask) }
                        }
                    ) { Text(if (wanted == saved) "Rebuild" else "Apply and rebuild") }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Packages", style = MaterialTheme.typography.titleSmall, color = colors.primary, modifier = Modifier.padding(horizontal = 4.dp))
                Text(
                    "They go to your user's profile, at once, without a rebuild.",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp)
                )
                SectionCard {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        val sorted = packages.sorted()
                        sorted.forEachIndexed { idx, p ->
                            if (idx > 0) HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.45f))
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(p, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                                TextButton(
                                    enabled = !busy,
                                    colors = ButtonDefaults.textButtonColors(contentColor = colors.error),
                                    onClick = {
                                        packages = packages - p
                                        scope.launch { message = managed.removePackage(p).error }
                                    }
                                ) { Text("Remove") }
                            }
                        }
                        if (sorted.isNotEmpty()) HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.45f))
                        PackageSearch(managed, enabled = !busy, have = packages) { pkg ->
                            scope.launch {
                                message = null
                                var u = managed.addPackage(pkg.attr, false)
                                u.blocked?.let { plan -> if (ask.ask(plan)) u = managed.addPackage(pkg.attr, true) }
                                packages = managed.store.packages
                                message = u.error.takeIf { u.blocked == null }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** A search of the release's package index, offering [onPick] for each result not in [have]. */
@Composable
fun PackageSearch(managed: ManagedFeature, enabled: Boolean, have: Set<String>, action: String = "Add", onPick: (Package) -> Unit) {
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
    failed?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.error) }
    val list = all
    if (query.isNotBlank() && list == null && failed == null) {
        Text("Loading the package list…", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
    }
    val results = remember(list, query) { list?.let { PackageIndex.search(it, query) }.orEmpty() }
    for (p in results) {
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("${p.attr} ${p.version}", style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (p.description.isNotEmpty()) {
                    Text(p.description, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            if (p.attr !in have) TextButton(enabled = enabled, onClick = { onPick(p) }) { Text(action) }
        }
    }
}
