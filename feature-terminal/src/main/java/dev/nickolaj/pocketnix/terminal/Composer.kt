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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import dev.nickolaj.pocketnix.core.guard

/**
 * A native text field above the keys, for the IME's autocorrect and
 * dictation; its text, [draft], goes to the terminal as a bracketed paste.
 */
@Composable
internal fun Composer(controller: TerminalController, draft: MutableState<String>, place: ComposerPlace? = null) {
    var text by draft
    // Starts at the text's end, for a field that comes back to be typed on in.
    var field by remember { mutableStateOf(TextFieldValue(text, TextRange(text.length))) }
    if (field.text != text) field = TextFieldValue(text, TextRange(text.length))

    // Kept when no running tab took it, so a dictated paragraph isn't lost to an ended tab.
    fun send(submit: Boolean) {
        if (controller.paste(text, submit)) text = ""
    }
    Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = field,
            onValueChange = {
                field = it
                text = it.text
            },
            modifier = Modifier.weight(1f).let { m -> place?.let { m.keptFocus(controller, it) } ?: m },
            maxLines = 4,
            placeholder = { Text("Compose", color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)) },
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = true)
        )
        TextButton(onClick = { send(submit = false) }) { Text("Paste") }
        Button(onClick = { send(submit = true) }) { Text("Send") }
    }
}

/** Whether the person types in a terminal's composer, also while it's out of sight, as it is without the keyboard. */
internal class ComposerPlace {
    var typing = false
}

/** Gives the field the focus back where [place] says it had it, and [controller]'s terminal the keys while the field is gone. */
@Composable
private fun Modifier.keptFocus(controller: TerminalController, place: ComposerPlace): Modifier {
    val field = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { if (place.typing) field.requestFocus() }
    LaunchedEffect(focused) {
        // A field that goes away loses the focus too, and this effect with it.
        if (!focused) withFrameNanos {}
        place.typing = focused
    }
    DisposableEffect(controller) { onDispose { if (place.typing) guard("the composer's focus") { controller.focus() } } }
    return focusRequester(field).onFocusChanged { focused = it.isFocused }
}
