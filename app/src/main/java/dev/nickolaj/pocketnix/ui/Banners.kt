package dev.nickolaj.pocketnix.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.nickolaj.pocketnix.core.Banner
import dev.nickolaj.pocketnix.core.BannerTone
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.Light
import dev.nickolaj.pocketnix.core.UiAction
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.CopyButton

/** [status] of the host [name] in one line beside that name, for the launcher's page and the status dialog. */
internal fun statusText(status: GuestStatus, name: String): String = when {
    status.light == Light.BUSY -> "${status.short}…"
    else -> listOfNotNull(status.withReason, (status.phase as? VmPhase.Running)?.host?.takeUnless { it.equals(name, ignoreCase = true) }).joinToString(" · ")
}

@Composable
internal fun BannerLine(b: Banner, elevation: Dp = 0.dp) {
    val colors = MaterialTheme.colorScheme
    val (container, content, actionColor) = when (b.tone) {
        BannerTone.ERROR -> Triple(colors.errorContainer, colors.onErrorContainer, colors.onErrorContainer)
        BannerTone.ACCENT -> Triple(colors.secondaryContainer, colors.onSecondaryContainer, colors.onSecondaryContainer)
        BannerTone.NEUTRAL -> Triple(colors.surfaceContainerHighest, colors.onSurface, colors.primary)
    }
    val overflow = if (b.maxLines == Int.MAX_VALUE) TextOverflow.Clip else TextOverflow.Ellipsis
    val announced = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
    Surface(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = container,
        contentColor = content,
        shadowElevation = elevation
    ) {
        val textStyle = MaterialTheme.typography.bodySmall
        if (b.actions.isEmpty()) {
            Text(b.text, style = textStyle, maxLines = b.maxLines, overflow = overflow, modifier = announced.padding(horizontal = 14.dp, vertical = 10.dp))
            return@Surface
        }
        TextAndButtons(
            { Text(b.text, style = textStyle, maxLines = b.maxLines, overflow = overflow) },
            { for (a in b.actions) ActionButton(a, actionColor) },
            most = with(LocalDensity.current) { textStyle.lineHeight.roundToPx() } * LINES_BESIDE,
            announced.fillMaxWidth().padding(start = 14.dp, end = 6.dp, top = 4.dp, bottom = 4.dp)
        )
    }
}

/** The [buttons] beside the [text] where that makes it no higher than [most], in px, else under it. */
@Composable
private fun TextAndButtons(text: @Composable () -> Unit, buttons: @Composable () -> Unit, most: Int, modifier: Modifier) {
    Layout(
        {
            Box { text() }
            FlowRow(horizontalArrangement = Arrangement.End) { buttons() }
        },
        modifier
    ) { (words, flow), constraints ->
        val width = constraints.maxWidth
        val pad = 6.dp.roundToPx()
        val actions = flow.measure(Constraints(maxWidth = width))
        val left = width - actions.width
        val beside = left > 0 && words.minIntrinsicHeight(left) <= most
        val said = words.measure(Constraints(maxWidth = if (beside) left else width - pad))
        if (beside) {
            val height = maxOf(said.height + 2 * pad, actions.height)
            layout(width, height) {
                said.placeRelative(0, (height - said.height) / 2)
                actions.placeRelative(width - actions.width, (height - actions.height) / 2)
            }
        } else {
            layout(width, pad + said.height + actions.height) {
                said.placeRelative(0, pad)
                actions.placeRelative(width - actions.width, pad + said.height)
            }
        }
    }
}

/** [action]'s text button, in [color]. */
@Composable
internal fun ActionButton(action: UiAction, color: Color, modifier: Modifier = Modifier) {
    val run = { guard(action.label) { action.run() } }
    if (action.copies) {
        CopyButton(action.label, modifier = modifier, color = color, onCopy = run)
    } else {
        TextButton(run, modifier, colors = ButtonDefaults.textButtonColors(contentColor = color)) { Text(action.label) }
    }
}

/** The most lines of a banner's text that its buttons stand beside: more is a narrow column. */
internal const val LINES_BESIDE = 3
