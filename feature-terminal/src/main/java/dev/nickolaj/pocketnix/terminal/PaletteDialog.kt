package dev.nickolaj.pocketnix.terminal

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.closeGlyph
import dev.nickolaj.pocketnix.coreui.enterGlyph
import dev.nickolaj.pocketnix.coreui.searchGlyph

/**
 * The command palette: the current tab's actions, the module's snippets and the
 * user's shell history, filtered as you type. Tapping an action runs it; tapping
 * any other row types it into the current tab, and its Enter button also presses Enter.
 */
@Composable
internal fun PaletteDialog(terminal: TerminalFeature, control: ControlChannel, controller: TerminalController, onDismiss: () -> Unit) {
    val config by control.config.collectAsState()
    var history by remember { mutableStateOf<List<String>>(emptyList()) }
    var query by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    val colors = MaterialTheme.colorScheme
    LaunchedEffect(Unit) {
        focus.requestFocus()
        history = terminal.history()
    }
    val actions = remember(controller) {
        if (!controller.jumpsToPrompts) {
            emptyList()
        } else {
            listOf(PaletteAction(PREVIOUS_PROMPT) { controller.jumpToPrompt(-1) }, PaletteAction(NEXT_PROMPT) { controller.jumpToPrompt(1) })
        }
    }
    val rows = remember(config, history, query) { Palette.entries(config?.snippets.orEmpty(), history, query, actions) }

    fun pick(e: PaletteEntry, submit: Boolean) {
        val action = e.action
        if (action != null) guard("running ${e.label}", action) else controller.paste(e.command, submit)
        onDismiss()
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Box(
            Modifier
                .fillMaxSize()
                .pointerInput(Unit) { detectTapGestures { onDismiss() } }
                .safeDrawingPadding()
                .imePadding()
                .padding(horizontal = 12.dp, vertical = 12.dp),
            contentAlignment = Alignment.TopCenter
        ) {
            Surface(
                Modifier
                    .widthIn(max = 560.dp)
                    .fillMaxWidth()
                    .pointerInput(Unit) {},
                shape = RoundedCornerShape(24.dp),
                color = colors.surfaceContainerHigh,
                shadowElevation = 8.dp
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextField(
                            value = query,
                            onValueChange = { query = it },
                            placeholder = { Text("Filter actions, snippets and history") },
                            leadingIcon = { Canvas(Modifier.size(20.dp)) { searchGlyph(colors.onSurfaceVariant) } },
                            trailingIcon = if (query.isNotEmpty()) {
                                {
                                    IconButton({ query = "" }, Modifier.semantics { contentDescription = "Clear filter" }) {
                                        Canvas(Modifier.size(18.dp)) { closeGlyph(colors.onSurfaceVariant) }
                                    }
                                }
                            } else {
                                null
                            },
                            singleLine = true,
                            shape = RoundedCornerShape(20.dp),
                            colors = TextFieldDefaults.colors(
                                focusedContainerColor = colors.surfaceContainerHighest,
                                unfocusedContainerColor = colors.surfaceContainerHighest,
                                focusedIndicatorColor = Color.Transparent,
                                unfocusedIndicatorColor = Color.Transparent
                            ),
                            modifier = Modifier.weight(1f).focusRequester(focus)
                        )
                        TextButton(onClick = onDismiss) { Text("Close") }
                    }
                    if (rows.isEmpty()) {
                        Text(
                            "Nothing matches.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 16.dp)
                        )
                    } else {
                        LazyColumn(Modifier.weight(1f, fill = false)) {
                            itemsIndexed(rows) { i, e ->
                                if (i > 0) HorizontalDivider(Modifier.padding(horizontal = 8.dp), color = colors.outlineVariant.copy(alpha = 0.45f))
                                PaletteRow(e, onPick = { pick(e, e.submit) }, onRun = { pick(e, true) })
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PaletteRow(e: PaletteEntry, onPick: () -> Unit, onRun: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    if (e.action != null) {
        Text(
            e.label,
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .clickable(onClick = onPick)
                .padding(horizontal = 12.dp, vertical = 12.dp),
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium
        )
        return
    }
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onPick)
            .padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            if (e.snippet) Text(e.label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                e.command,
                fontFamily = FontFamily.Monospace,
                fontSize = if (e.snippet) 11.sp else 13.sp,
                color = if (e.snippet) colors.onSurfaceVariant else colors.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        IconButton(onClick = onRun, Modifier.semantics { contentDescription = "Run ${e.label.ifEmpty { e.command }}" }) {
            Canvas(Modifier.size(20.dp)) { enterGlyph(colors.primary) }
        }
    }
}
