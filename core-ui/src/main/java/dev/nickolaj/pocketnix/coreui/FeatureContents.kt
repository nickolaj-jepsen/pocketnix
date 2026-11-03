package dev.nickolaj.pocketnix.coreui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import dev.nickolaj.pocketnix.core.FeatureContent
import dev.nickolaj.pocketnix.core.guard

/** [FeatureContent] drawn by a composable. */
class ComposeContent(val draw: @Composable () -> Unit) : FeatureContent

/** Draws this; nothing for content that isn't drawn by itself, as a [TabSurface] isn't. */
@Composable
fun FeatureContent.Draw() {
    (this as? ComposeContent)?.draw?.invoke()
}

/**
 * A [dev.nickolaj.pocketnix.core.TabEntry]'s content area, which several tabs
 * may share. [key] identifies it across the entries' updates. A [lasting]
 * surface stays composed under whichever tab shows, as a view that mustn't be
 * rebuilt; the others are composed only while their tab shows. An entry with
 * other content isn't a tab: its content draws itself in the strip.
 */
class TabSurface(
    val key: String,
    val lasting: Boolean,
    /** Fills the content area; `shown` is whether the screen shows it: its tab is selected and has the room. */
    val body: @Composable (shown: Boolean) -> Unit,
    /** What goes below the content area while its tab shows. */
    val footer: @Composable () -> Unit
) : FeatureContent

/** Asks [question] before a destructive tap; [onYes] runs after [onDismiss], and what it throws is contained ([guard]). */
@Composable
fun ConfirmDialog(question: String, onDismiss: () -> Unit, onYes: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        text = { Text(question) },
        confirmButton = {
            TextButton(onClick = {
                onDismiss()
                guard("the answer to '$question'") { onYes() }
            }) { Text("Yes") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
