package dev.nickolaj.pocketnix.managed

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.nickolaj.pocketnix.agent.Plan
import dev.nickolaj.pocketnix.coreui.ConfirmDialog
import dev.nickolaj.pocketnix.coreui.PlanAskDialog
import dev.nickolaj.pocketnix.coreui.SectionCard

/** What a sheet asks before it does [yes]. */
internal class Asking(val question: String, val yesLabel: String, val destructive: Boolean = false, val yes: () -> Unit)

/** Shows [asking], until [onDismiss], and what work that was already begun waits for. */
@Composable
internal fun SheetQuestions(feature: ManagedFeature, asking: Asking?, onDismiss: () -> Unit) {
    asking?.let { ConfirmDialog(it.question, onDismiss, confirmLabel = it.yesLabel, destructive = it.destructive, onYes = it.yes) }
    val question by feature.question.collectAsState()
    question?.let { PlanAskDialog(it.plan, it::answer) }
}

internal fun meteredQuestion(what: String) = "This network is metered. Download $what anyway?"

/**
 * What to ask before a guest that [runs] sessions as a user, null for one that doesn't say, gets [wanted] in place of
 * [saved], as another user has another home and a [metered] network costs; null for nothing.
 */
internal fun applyQuestion(runs: String?, saved: Selections, wanted: Selections, metered: Boolean): String? {
    val now = runs ?: saved.user
    // Root is a guest's before its first rebuild.
    val moves = wanted.user != saved.user && wanted.user != now && now.isNotEmpty() && now != "root"
    return listOfNotNull(
        "Change the user name to ${wanted.user}? That's another user, who starts in /home/${wanted.user}, empty if it's new. What $now has stays in /home/$now.".takeIf { moves },
        meteredQuestion("what the change needs").takeIf { metered }
    ).joinToString("\n\n").ifEmpty { null }
}

/** Why [Selections.USER_NAME] refuses a name. */
internal const val USER_NAME_RULE = "Lowercase letters, digits, - and _, starting with a letter or _"

/** A card under its [title], with a [note] on what it holds. */
@Composable
internal fun SheetSection(title: String, note: String? = null, content: @Composable ColumnScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    val aside = Modifier.padding(horizontal = 4.dp)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, aside, style = MaterialTheme.typography.titleSmall, color = colors.primary)
        note?.let { Text(it, aside, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant) }
        SectionCard(content = content)
    }
}

/** A switch for each of [SERVICES], those in [on] turned on. */
@Composable
internal fun ServiceSwitches(on: Set<String>, enabled: Boolean = true, change: (Set<String>) -> Unit) {
    for (s in SERVICES) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f)) {
                Text(s.label, style = MaterialTheme.typography.bodyLarge)
                Text(s.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(s.id in on, { change(if (it) on + s.id else on - s.id) }, enabled = enabled)
        }
    }
}

internal fun wouldCompile(what: String, plan: Plan, button: String) = "$what would compile on the phone: ${plan.builds.joinToString(", ")}. $button asks before it does."

/** Why [what] isn't done: what it would compile, which [button] asks about first, else [error] of why it failed. */
@Composable
internal fun Unfinished(failure: Failure, what: String, button: String, error: (String) -> String = { it }) {
    val plan = failure.blocked ?: return ErrorBox(error(failure.why))
    Text(wouldCompile(what, plan, button), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun ErrorBox(text: String) {
    val colors = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp), color = colors.errorContainer) {
        Text(text, Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium, color = colors.onErrorContainer)
    }
}
