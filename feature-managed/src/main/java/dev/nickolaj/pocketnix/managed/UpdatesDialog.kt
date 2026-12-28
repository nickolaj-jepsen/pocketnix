package dev.nickolaj.pocketnix.managed

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.Generation
import dev.nickolaj.pocketnix.agent.GuestStorage
import dev.nickolaj.pocketnix.agent.HostState
import dev.nickolaj.pocketnix.agent.Plan
import dev.nickolaj.pocketnix.agent.Updates
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.coreui.FullScreenSheet
import dev.nickolaj.pocketnix.coreui.SectionCard
import dev.nickolaj.pocketnix.coreui.megabytes
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The updates and generations (docs/updates.md) of the guest that [feature] and
 * [control] are of. [hostState] tells a metered network, [rebootQuestion] what
 * a reboot ends, and [reboot] has the guest reboot. [onBack] is as [FullScreenSheet] has it.
 */
@Composable
fun UpdatesDialog(
    feature: ManagedFeature,
    control: ControlChannel,
    hostState: StateFlow<HostState?>,
    rebootQuestion: () -> String,
    reboot: () -> Unit,
    onDismiss: () -> Unit,
    onBack: (() -> Unit)? = null
) {
    val updates by control.updates.collectAsState()
    val link by control.link.collectAsState()
    val scope = rememberCoroutineScope()
    var refused by remember { mutableStateOf<String?>(null) }
    val host by hostState.collectAsState()
    var asking by remember { mutableStateOf<Asking?>(null) }
    val config by control.config.collectAsState()
    val managed = config?.managedFlake != null
    val working by feature.working.collectAsState()
    val failures by feature.failures.collectAsState()
    val choices by feature.choices.collectAsState()
    SheetQuestions(feature, asking) { asking = null }
    // A desktop's `switch` changes generations without telling the agent.
    LaunchedEffect(Unit) { control.refreshUpdates() }
    var storage by remember { mutableStateOf<StorageUse?>(null) }
    // Read again as each operation ends: a reclaim, a prune and an update all change it.
    val idleOp = updates?.takeIf { !it.busy }?.op
    LaunchedEffect(idleOp) {
        if (idleOp == null) return@LaunchedEffect
        val guest = feature.storage()
        storage = StorageUse(withContext(Dispatchers.IO) { feature.phone.diskAllocated() }, guest)
    }

    fun send(type: String, pin: String? = null) {
        scope.launch { refused = feature.updateRequest(type, pin) }
    }

    /** Runs [work], which downloads [what], after a yes where the network is metered. */
    fun download(what: String, yesLabel: String, work: () -> Unit) {
        refused = null
        if (host?.metered == true) asking = Asking(meteredQuestion(what), yesLabel, yes = work) else work()
    }

    FullScreenSheet(SYSTEM, onDismiss, dismissLabel = "Close", onBack = onBack) {
        val u = updates
        if (u == null) {
            Column(Modifier.weight(1f).padding(16.dp)) {
                Text("The VM isn't answering. What there is to do here shows once it does.", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            val busy = u.busy || working != null
            Column(
                Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                SectionCard {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        SystemState(u, working, failure = systemFailure(refused, failures, u), choicesCompile = failures[Work.CHOICES]?.blocked.takeIf { choices.waiting })
                        if (u.sources.isNotEmpty()) {
                            if (managed) Text("Update also applies what you changed in the VM's configuration.nix.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(enabled = !busy, onClick = { download("the update", "Update", feature::startUpdate) }) { Text("Update") }
                                OutlinedButton(enabled = !busy, onClick = { send(Wire.TYPE_UPDATE_CHECK, pin = if (managed) feature.release.pin else null) }) { Text("Check for updates") }
                                // A check or download can hang on a build host that went away; a switch must finish.
                                if (u.busy && u.state != "switching") {
                                    TextButton(onClick = { send(Wire.TYPE_UPDATE_CANCEL) }, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Cancel") }
                                }
                            }
                        }
                        if (u.rebootPending) {
                            Divider()
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("Part of the last change waits for a reboot.", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                                TextButton(enabled = link is ControlChannel.Link.Up && !u.rebootCuts, onClick = { asking = Asking(rebootQuestion(), "Reboot", destructive = true, yes = reboot) }) { Text("Reboot") }
                            }
                        }
                        if (u.log.isNotEmpty() && (u.busy || u.error != null)) Log(u.log)
                    }
                }

                SheetSection("Storage") {
                    Row(
                        Modifier.fillMaxWidth().padding(16.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(storage?.let(::storageText) ?: "…", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        OutlinedButton(enabled = !busy, onClick = { send(Wire.TYPE_RECLAIM) }) { Text("Free up space") }
                    }
                }

                SheetSection("Generations", "Every update or change makes one. Switch goes back to an older one; your files stay as they are.") {
                    u.generations.forEachIndexed { idx, g ->
                        if (idx > 0) Divider(Modifier.padding(horizontal = 16.dp))
                        GenerationRow(g, enabled = !busy) {
                            asking = Asking("Switch the VM to generation ${g.number}, of ${generationTime(g)}? Your files stay as they are.", "Switch") {
                                refused = null
                                feature.startSwitch(g.number)
                            }
                        }
                    }
                    choices.selections?.takeIf { managed }?.let { saved ->
                        if (u.generations.isNotEmpty()) Divider(Modifier.padding(horizontal = 16.dp))
                        KeepGenerations(saved.keepGenerations, enabled = !busy) { keep ->
                            download("what the change needs", "Apply") { feature.startRebuild(saved.copy(keepGenerations = keep)) }
                        }
                    }
                }
            }
        }
    }
}

/** What went wrong last, once: [u]'s own error counts where no work begun here failed with it. */
internal fun systemFailure(refused: String?, failures: Map<Work, Failure>, u: Updates): String? {
    if (u.busy) return null
    fun told(work: Work) = failures[work]?.takeIf { it.blocked == null }?.let { notDone(work, it.why) }
    val agents = u.error?.takeIf { e -> u.blocked == null && failures.values.none { it.why == e } }
    return refused?.let { "Failed: $it" } ?: told(Work.SWITCH) ?: told(Work.UPDATE) ?: agents?.let { "Failed: $it" } ?: told(Work.CHOICES)
}

/** What the system is at, with why the last work on it failed, and what an update would do. [choicesCompile] is what the last change stopped short of. */
@Composable
private fun SystemState(u: Updates, working: Work?, failure: String?, choicesCompile: Plan?) {
    val colors = MaterialTheme.colorScheme

    @Composable
    fun Small(text: String) = Text(text, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)

    Text(updateStatus(u, working), style = MaterialTheme.typography.bodyLarge)
    if (u.busy) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        return
    }
    failure?.let { ErrorBox(it) }
    choicesCompile?.let { Small(wouldCompile("Your last change", it, "Update")) }
    updateName(u)?.let { Small(it) }
    u.plan?.takeIf { u.available != null }?.let { p ->
        Small(
            listOfNotNull(
                "Downloads ${megabytes(p.download)}.".takeIf { p.download > 0 },
                "Compiles on the phone: ${p.builds.joinToString(", ")}.".takeIf { p.builds.isNotEmpty() }
            ).joinToString(" ").ifEmpty { "Nothing to download or compile." }
        )
    }
}

@Composable
private fun Log(lines: List<String>) = Text(
    lines.takeLast(12).joinToString("\n"),
    fontFamily = FontFamily.Monospace,
    fontSize = 11.sp,
    lineHeight = 14.sp,
    modifier = Modifier
        .fillMaxWidth()
        .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(10.dp))
        .padding(10.dp)
)

@Composable
private fun Divider(modifier: Modifier = Modifier) = HorizontalDivider(modifier, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

/** How many older generations stay, [saved] now; [onApply] gets another number. */
@Composable
private fun KeepGenerations(saved: Int, enabled: Boolean, onApply: (Int) -> Unit) {
    var keep by remember(saved) { mutableStateOf(saved.toString()) }
    val wanted = keep.toIntOrNull()
    Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            keep,
            { v -> keep = v.filter(Char::isDigit).take(2) },
            Modifier.weight(1f),
            label = { Text("Older generations to keep") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
        )
        OutlinedButton(enabled = enabled && wanted != null && wanted != saved, onClick = { wanted?.let(onApply) }) { Text("Apply") }
    }
}

private fun generationTime(g: Generation): String = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(g.date * 1000))

@Composable
private fun GenerationRow(g: Generation, enabled: Boolean, onSwitch: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("#${g.number}", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                if (g.current) StatusBadge("current", colors.secondaryContainer, colors.onSecondaryContainer)
                if (g.booted) StatusBadge("booted", colors.surfaceContainerHighest, colors.onSurfaceVariant)
            }
            Text(
                listOfNotNull(generationTime(g), g.label).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (!g.current) OutlinedButton(enabled = enabled, onClick = onSwitch) { Text("Switch") }
    }
}

@Composable
private fun StatusBadge(label: String, container: androidx.compose.ui.graphics.Color, content: androidx.compose.ui.graphics.Color) {
    Surface(shape = RoundedCornerShape(6.dp), color = container) {
        Text(label, Modifier.padding(horizontal = 6.dp, vertical = 2.dp), style = MaterialTheme.typography.labelSmall, color = content)
    }
}

/** What the disk takes of the phone ([phone], bytes), and the guest's own view of it when the agent answered. */
private data class StorageUse(val phone: Long, val guest: GuestStorage?)

private fun storageText(s: StorageUse): String {
    val phone = "Takes ${megabytes(s.phone)} of the phone."
    val g = s.guest ?: return phone
    return "$phone The VM uses ${megabytes(g.used)} and has room for ${megabytes(g.available)} more."
}
