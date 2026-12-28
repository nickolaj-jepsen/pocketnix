package dev.nickolaj.pocketnix.coreui

import android.view.WindowInsetsController
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import kotlinx.coroutines.delay

/** Makes the dialog around it look like a screen of its own: nothing dimmed behind it, and the system bars' icons in the theme's colour. */
@Composable
fun FullScreenWindow() {
    val view = LocalView.current
    val light = MaterialTheme.colorScheme.surface.luminance() > 0.5f
    SideEffect {
        val window = (view.parent as? DialogWindowProvider)?.window ?: return@SideEffect
        window.setDimAmount(0f)
        val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        window.insetsController?.setSystemBarsAppearance(if (light) mask else 0, mask)
    }
}

/**
 * A full-screen modal sheet with a title bar, safe-drawing padding and a max-width content column.
 * [onBack] adds a leading back chevron (for drill-down screens), and is what Android's Back then does; [actions] sit before [dismissLabel].
 */
@Composable
fun FullScreenSheet(
    title: String,
    onDismiss: () -> Unit,
    dismissLabel: String = "Done",
    onBack: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
    content: @Composable ColumnScope.() -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Dialog(onDismissRequest = onBack ?: onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        FullScreenWindow()
        Surface(Modifier.fillMaxSize(), color = colors.surface) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().wrapContentWidth().widthIn(max = 600.dp).fillMaxWidth()) {
                Row(
                    Modifier.fillMaxWidth().padding(start = if (onBack != null) 4.dp else 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (onBack != null) {
                        IconButton(onClick = onBack, Modifier.semantics { contentDescription = "Back" }) {
                            Canvas(Modifier.size(22.dp)) { chevronGlyph(colors.onSurface, 270f) }
                        }
                    }
                    Text(
                        title,
                        style = MaterialTheme.typography.titleLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).semantics { heading() }
                    )
                    actions()
                    TextButton(onClick = onDismiss) { Text(dismissLabel) }
                }
                HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.5f))
                content()
            }
        }
    }
}

/** A rounded tonal card for grouping related rows or items in a sheet. */
@Composable
fun SectionCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        content = { Column(Modifier.fillMaxWidth(), content = content) }
    )
}

/** A full-width clickable row, with a trailing chevron if it [opens] a screen of its own; one that [destroys] something looks it. */
@Composable
fun SheetLinkRow(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    detail: String? = null,
    enabled: Boolean = true,
    opens: Boolean = true,
    destroys: Boolean = false
) {
    val colors = MaterialTheme.colorScheme
    val faded = if (enabled) 1f else DISABLED_ALPHA
    Row(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .heightIn(min = 52.dp)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyLarge, color = (if (destroys) colors.error else colors.onSurface).copy(alpha = faded))
            if (detail != null) Text(detail, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant.copy(alpha = faded))
        }
        if (opens) Canvas(Modifier.size(20.dp)) { chevronGlyph(colors.onSurfaceVariant.copy(alpha = faded), 90f) }
    }
}

/** Material's own for what is disabled. */
private const val DISABLED_ALPHA = 0.38f

private const val COPIED_FEEDBACK_MS = 1500L

/** A text button that briefly flips to "Copied" with a check mark after [onCopy] runs. */
@Composable
fun CopyButton(label: String, modifier: Modifier = Modifier, enabled: Boolean = true, color: Color = MaterialTheme.colorScheme.primary, onCopy: () -> Unit) {
    var copied by remember { mutableStateOf(false) }
    var seq by remember { mutableIntStateOf(0) }
    LaunchedEffect(seq) {
        if (seq == 0) return@LaunchedEffect
        copied = true
        delay(COPIED_FEEDBACK_MS)
        copied = false
    }
    TextButton(
        enabled = enabled,
        onClick = {
            onCopy()
            seq++
        },
        modifier = modifier,
        colors = ButtonDefaults.textButtonColors(contentColor = color)
    ) {
        if (copied) {
            Canvas(Modifier.size(16.dp)) { checkGlyph(color) }
            Spacer(Modifier.width(4.dp))
            Text("Copied")
        } else {
            Text(label)
        }
    }
}
