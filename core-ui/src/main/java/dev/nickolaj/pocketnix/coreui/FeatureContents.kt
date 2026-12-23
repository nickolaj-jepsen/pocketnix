package dev.nickolaj.pocketnix.coreui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import dev.nickolaj.pocketnix.core.FeatureContent
import dev.nickolaj.pocketnix.core.guard

/** [FeatureContent] drawn by a composable. */
class ComposeContent(val draw: @Composable () -> Unit) : FeatureContent

/** Draws this; nothing for content that isn't drawn by itself, as a [ShellPage] isn't. */
@Composable
fun FeatureContent.Draw() {
    (this as? ComposeContent)?.draw?.invoke()
}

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
