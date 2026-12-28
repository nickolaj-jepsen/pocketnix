package dev.nickolaj.pocketnix.ui

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.nickolaj.pocketnix.Verdict
import dev.nickolaj.pocketnix.core.Requirement
import dev.nickolaj.pocketnix.core.RequirementPrompt
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.CopyButton
import dev.nickolaj.pocketnix.coreui.Draw
import dev.nickolaj.pocketnix.coreui.checkGlyph
import dev.nickolaj.pocketnix.coreui.closeGlyph

/** Whether the requirements and the setup form show: while [missing] has any and the VM is off, a failed start included. */
internal fun showsRequirements(phase: VmPhase, missing: List<Requirement>): Boolean = missing.isNotEmpty() && phase.off

/**
 * What stands between the guest and a start by [verdict]: the setup's steps, below the way to a machine for who needs no
 * VM, or [prompts] alone. In a column, which the caller scrolls. [connectBlocked] says why nothing can be connected, or
 * null.
 */
@Composable
internal fun GuestNeeds(verdict: Verdict, prompts: List<RequirementPrompt>, connectBlocked: String?, onConnect: () -> Unit) {
    val steps = (verdict as? Verdict.NeedsSetup)?.steps.orEmpty()
    if (steps.isNotEmpty()) {
        FilledTonalButton(onClick = onConnect, Modifier.fillMaxWidth(), enabled = connectBlocked == null) { Text(CONNECT) }
        connectBlocked?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        Spacer(Modifier.height(16.dp))
        return SetupSteps(setupSteps(steps), prompts)
    }
    val listed = prompts.filter { it.text.isNotEmpty() }
    if (listed.isNotEmpty()) Requirements(listed)
    for (p in prompts) p.content?.let { key(p.requirement.id) { it.Draw() } }
}

@Composable
internal fun Requirements(prompts: List<RequirementPrompt>, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Before the VM can start:", style = MaterialTheme.typography.titleMedium)
        for (p in prompts) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Canvas(Modifier.size(16.dp)) { closeGlyph(colors.error) }
                Text(p.text, style = MaterialTheme.typography.bodyMedium)
            }
            p.fix?.let { fix -> TextButton(onClick = { guard(fix.label) { fix.run() } }) { Text(fix.label) } }
        }
        Spacer(Modifier.padding(4.dp))
    }
}

/** Requirements of one title, which the first screen shows as one step. */
internal class SetupStep(val title: String, private val requirements: List<Requirement>) {
    val unmet: List<Requirement> get() = requirements.filter { !it.satisfied }

    val done: Boolean get() = unmet.isEmpty()

    /** What's left to run for it on a computer, a line for each command. */
    val commands: String get() = unmet.filter { it.command }.joinToString("\n") { it.fix }
}

internal fun setupSteps(requirements: List<Requirement>): List<SetupStep> = requirements.groupBy { it.title.ifEmpty { it.fix } }.map { (title, of) -> SetupStep(title, of) }

/**
 * The first screen as numbered [steps], met ones ticked, each unmet one with
 * its prompts from [prompts]: adb commands to copy, a fix, or a feature's
 * form. A prompt for no step follows them.
 */
@Composable
internal fun SetupSteps(steps: List<SetupStep>, prompts: List<RequirementPrompt>) {
    val byId = prompts.associateBy { it.requirement.id }
    val current = steps.indexOfFirst { !it.done }
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text("Set up Linux on this phone", style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
            Text("${steps.count { it.done }} of ${steps.size} done", style = MaterialTheme.typography.bodySmall, color = dim)
        }
        steps.forEachIndexed { i, step ->
            Step(i + 1, step.title, done = step.done, current = i == current) {
                if (step.commands.isNotEmpty()) {
                    Text(
                        "Android lets only adb grant this. Run it from a computer with the phone connected, or let pocketnix provision run it for you.",
                        style = MaterialTheme.typography.bodySmall,
                        color = dim
                    )
                    CommandBlock(step.commands)
                }
                for (r in step.unmet) {
                    val prompt = byId[r.id]
                    when {
                        r.command -> {}
                        prompt != null && prompt.text.isNotEmpty() -> Text(prompt.text, style = MaterialTheme.typography.bodyMedium)
                        prompt?.content == null -> Text(r.fix, style = MaterialTheme.typography.bodyMedium)
                    }
                    prompt?.fix?.let { fix -> TextButton(onClick = { guard(fix.label) { fix.run() } }) { Text(fix.label) } }
                    prompt?.content?.let { key(r.id) { it.Draw() } }
                }
            }
        }
        for (p in prompts.filter { p -> steps.none { s -> s.unmet.any { it.id == p.requirement.id } } }) {
            if (p.text.isNotEmpty()) Text(p.text, style = MaterialTheme.typography.bodyMedium)
            p.content?.let { key(p.requirement.id) { it.Draw() } }
        }
    }
}

/** One of [SetupSteps]: its [number] or a tick, its [title], and below it [body]. */
@Composable
internal fun Step(number: Int, title: String, done: Boolean, current: Boolean, body: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(
            Modifier
                .size(28.dp)
                .background(if (done) colors.primary else Color.Transparent, CircleShape)
                .border(1.5.dp, if (done || current) colors.primary else colors.outlineVariant, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            if (done) {
                Canvas(Modifier.size(16.dp)) { checkGlyph(colors.onPrimary) }
            } else {
                Text(
                    "$number",
                    color = if (current) colors.primary else colors.onSurfaceVariant,
                    style = MaterialTheme.typography.labelMedium
                )
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.titleMedium,
                color = if (done) colors.onSurfaceVariant else colors.onSurface,
                modifier = Modifier
                    .padding(top = 2.dp)
                    .clearAndSetSemantics { contentDescription = "Step $number, $title, ${if (done) "done" else "to do"}" }
            )
            body()
        }
    }
}

/** [command], which may be several, to read, select or copy, for a computer's shell. */
@Composable
internal fun CommandBlock(command: String) {
    val context = LocalContext.current
    Row(
        Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(12.dp))
            .padding(start = 12.dp, top = 4.dp, bottom = 4.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        SelectionContainer(Modifier.weight(1f).padding(vertical = 6.dp)) {
            Text(command, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
        }
        CopyButton("Copy") {
            guard("copying an adb command") {
                context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("adb command", command))
            }
        }
    }
}
