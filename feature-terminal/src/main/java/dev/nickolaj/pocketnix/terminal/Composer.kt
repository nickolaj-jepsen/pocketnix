package dev.nickolaj.pocketnix.terminal

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.Glyph
import dev.nickolaj.pocketnix.coreui.closeGlyph
import dev.nickolaj.pocketnix.coreui.enterGlyph

/**
 * A native text field over the keyboard, for the IME's autocorrect and
 * dictation; its text, [draft], goes to the terminal as a bracketed paste.
 */
@Composable
internal fun Composer(controller: TerminalController, draft: MutableState<String>, place: ComposerPlace, onClose: () -> Unit) {
    var text by draft
    // Starts at the text's end, for a field that comes back to be typed on in.
    var field by remember { mutableStateOf(TextFieldValue(text, TextRange(text.length))) }
    if (field.text != text) field = TextFieldValue(text, TextRange(text.length))
    val colors = MaterialTheme.colorScheme
    val hasText = text.isNotEmpty()

    // Kept when no running tab took it, so a dictated paragraph isn't lost to an ended tab.
    fun send(submit: Boolean) {
        if (controller.paste(text, submit)) text = ""
    }
    val closeButton = @Composable {
        IconButton(onClick = onClose, modifier = Modifier.semantics { contentDescription = CLOSE_COMPOSER }) {
            CompositionLocalProvider(LocalContentColor provides colors.onSurfaceVariant) { Glyph { closeGlyph(it) } }
        }
    }
    val sendButtons = @Composable {
        TextButton(enabled = hasText, onClick = { send(submit = false) }) { Text("Insert") }
        FilledIconButton(
            enabled = hasText,
            onClick = { send(submit = true) },
            modifier = Modifier.semantics { contentDescription = "Send" }
        ) {
            val ink = if (hasText) colors.onPrimary else colors.onSurface.copy(alpha = 0.38f)
            Canvas(Modifier.size(20.dp)) { enterGlyph(ink) }
        }
    }
    val low = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() } < LOW_WINDOW.dp
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val beside = maxWidth >= BUTTONS_BESIDE.dp * LocalDensity.current.fontScale
        Column(Modifier.padding(horizontal = 8.dp, vertical = 6.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                // Away from Send, which is for the thumb.
                if (beside) closeButton()
                TextField(
                    value = field,
                    onValueChange = {
                        field = it
                        text = it.text
                    },
                    modifier = Modifier.weight(1f).keptFocus(controller, place),
                    // Under a phone held sideways, more would push the keys' row off the screen. The text scrolls.
                    maxLines = if (low) 1 else 4,
                    placeholder = { Text("Compose", color = colors.onSurfaceVariant) },
                    shape = RoundedCornerShape(22.dp),
                    colors = TextFieldDefaults.colors(
                        focusedContainerColor = colors.surfaceContainerHigh,
                        unfocusedContainerColor = colors.surfaceContainerHigh,
                        focusedIndicatorColor = Color.Transparent,
                        unfocusedIndicatorColor = Color.Transparent
                    ),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = true)
                )
                if (beside) sendButtons()
            }
            if (!beside) {
                Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
                    closeButton()
                    Spacer(Modifier.weight(1f))
                    sendButtons()
                }
            }
        }
    }
}

/** The composer's width, in dp at the default font size, from which its buttons leave the field room for a line of text. */
private const val BUTTONS_BESIDE = 400

/** The height in dp under which a window has no room for more than a line of text over the keyboard. */
private const val LOW_WINDOW = 480

/** Whether the person types in a terminal's composer, also while it's out of sight, as it is without the keyboard. */
internal class ComposerPlace {
    var typing = false

    /** Gives the field the focus and the keyboard; null while there is no field. */
    var show: (() -> Unit)? = null

    /** The keyboard is to come up: it's the field's if the person types there. False when it isn't. */
    fun takesKeyboard(): Boolean {
        val field = show?.takeIf { typing } ?: return false
        field()
        return true
    }
}

/** Gives the field the focus back where [place] says it had it, and [controller]'s terminal the keys while the field is gone. */
@Composable
private fun Modifier.keptFocus(controller: TerminalController, place: ComposerPlace): Modifier {
    val field = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    var focused by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { if (place.typing) field.requestFocus() }
    LaunchedEffect(focused) {
        // A field that goes away loses the focus too, and this effect with it.
        if (!focused) withFrameNanos {}
        place.typing = focused
    }
    DisposableEffect(controller) {
        val show = {
            field.requestFocus()
            keyboard?.show()
            Unit
        }
        place.show = show
        onDispose {
            if (place.show === show) place.show = null
            if (place.typing) guard("the composer's focus") { controller.focus() }
        }
    }
    return focusRequester(field).onFocusChanged { focused = it.isFocused }
}
