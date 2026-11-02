package dev.nickolaj.pocketnix.terminal

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp

/**
 * A native text field above the keys, for the IME's autocorrect and
 * dictation; its text goes to the terminal as a bracketed paste.
 */
@Composable
internal fun Composer(controller: TerminalController) {
    var text by rememberSaveable { mutableStateOf("") }

    // Kept when no running tab took it, so a dictated paragraph isn't lost to an ended tab.
    fun send(submit: Boolean) {
        if (controller.paste(text, submit)) text = ""
    }
    Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = text,
            onValueChange = { text = it },
            modifier = Modifier.weight(1f),
            maxLines = 4,
            placeholder = { Text("Compose", color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)) },
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = true)
        )
        TextButton(onClick = { send(submit = false) }) { Text("Paste") }
        Button(onClick = { send(submit = true) }) { Text("Send") }
    }
}
