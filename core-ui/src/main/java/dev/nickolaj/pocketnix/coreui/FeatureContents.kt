package dev.nickolaj.pocketnix.coreui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import dev.nickolaj.pocketnix.core.FeatureContent
import dev.nickolaj.pocketnix.core.guard

/** [FeatureContent] drawn by a composable. */
open class ComposeContent(val draw: @Composable () -> Unit) : FeatureContent

/** Draws this; nothing for content that isn't drawn by itself, as a [ShellPage] isn't. */
@Composable
fun FeatureContent.Draw() {
    (this as? ComposeContent)?.draw?.invoke()
}

/**
 * Asks [question] before a tap; [onYes] runs after [onDismiss], and what it throws is contained ([guard]).
 * [destructive] styles the confirm button with the theme's error colour.
 */
@Composable
fun ConfirmDialog(
    question: String,
    onDismiss: () -> Unit,
    confirmLabel: String = "Yes",
    destructive: Boolean = false,
    title: String? = null,
    onYes: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        title = title?.let { { Text(it) } },
        text = { Text(question) },
        confirmButton = {
            TextButton(
                onClick = {
                    onDismiss()
                    guard("the answer to '$question'") { onYes() }
                },
                colors = if (destructive) ButtonDefaults.textButtonColors(contentColor = colors.error) else ButtonDefaults.textButtonColors()
            ) { Text(confirmLabel) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
