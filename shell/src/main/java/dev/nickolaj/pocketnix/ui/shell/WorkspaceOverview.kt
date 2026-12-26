package dev.nickolaj.pocketnix.ui.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.WorkspaceSummary

/**
 * Niri-style vertical workspace chrome in the overview when more than one host exists:
 * - Peeking previous host workspace strip above the active strip (tap to switch)
 * - Active host pill right over the active strip
 * - Peeking next host workspace strip below the active strip, above [OverviewPane] (tap to switch)
 * - Minimal vertical workspace indicator rail on the right edge
 */
@Composable
internal fun WorkspaceOverview(
    workspaces: List<WorkspaceSummary>,
    cardsTopPx: Int,
    cardsBottomPx: Int,
    offsetPx: Float,
    opacity: Float,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    if (workspaces.size <= 1 || opacity <= 0.01f) return
    val currentIndex = workspaces.indexOfFirst { it.focused }.coerceAtLeast(0)
    val current = workspaces[currentIndex]
    val previous = workspaces.getOrNull(currentIndex - 1)
    val next = workspaces.getOrNull(currentIndex + 1)
    val density = LocalDensity.current

    Box(modifier.fillMaxSize().graphicsLayer { alpha = opacity }) {
        // Peeking previous workspace at the top edge, sliding with [offsetPx].
        if (previous != null) {
            Box(
                Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 6.dp)
                    .graphicsLayer { translationY = offsetPx }
            ) {
                PeekingWorkspaceRow(previous, onClick = { onSelect(previous.id) })
            }
        }

        // Active host pill just above the zoomed cards' captions.
        val headerY = with(density) { (cardsTopPx - (StripCaptions.ROOM_DP * this.density) - HEADER_GAP_DP * this.density).coerceAtLeast(if (previous != null) PEEK_RESERVE_DP * this.density else 6f * this.density) }
        Box(
            Modifier
                .align(Alignment.TopCenter)
                .graphicsLayer { translationY = headerY + offsetPx }
        ) {
            ActiveWorkspaceHeader(current)
        }

        // Peeking next workspace just below the zoomed cards.
        if (next != null) {
            Box(
                Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp)
                    .graphicsLayer { translationY = cardsBottomPx + with(density) { 8.dp.toPx() } + offsetPx }
            ) {
                PeekingWorkspaceRow(next, onClick = { onSelect(next.id) })
            }
        }

        // Right-edge Niri vertical workspace indicator rail.
        WorkspaceRail(
            workspaces = workspaces,
            onSelect = onSelect,
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .padding(end = 6.dp)
        )
    }
}

@Composable
private fun ActiveWorkspaceHeader(ws: WorkspaceSummary) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = colors.surfaceContainerHigh.copy(alpha = 0.92f),
        contentColor = colors.onSurface
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            StatusDot(ws)
            Text(ws.name, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("·", color = colors.onSurfaceVariant, fontSize = 12.sp)
            Text(workspaceSubtitle(ws), color = colors.onSurfaceVariant, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun PeekingWorkspaceRow(ws: WorkspaceSummary, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        Modifier
            .fillMaxWidth()
            .alpha(PEEK_ALPHA)
            .clip(RoundedCornerShape(16.dp))
            .clickable(role = Role.Button, onClickLabel = "Switch to ${ws.name}", onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        color = colors.surfaceContainerHigh,
        contentColor = colors.onSurface
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            StatusDot(ws)
            Column(Modifier.weight(1f)) {
                Text(ws.name, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(workspaceSubtitle(ws), color = colors.onSurfaceVariant, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            // Compact miniature preview pills of open pages on this host.
            val shown = ws.pageTitles.take(MAX_PREVIEW_PILLS)
            if (shown.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    for (t in shown) {
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(colors.surfaceContainerHighest)
                                .padding(horizontal = 6.dp, vertical = 3.dp)
                        ) {
                            Text(t.ifEmpty { "Window" }, fontSize = 10.sp, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    if (ws.pages > MAX_PREVIEW_PILLS) {
                        Text("+${ws.pages - MAX_PREVIEW_PILLS}", fontSize = 10.sp, color = colors.onSurfaceVariant)
                    }
                }
            }
            if (ws.attention > 0) {
                Box(Modifier.size(7.dp).background(colors.primary, CircleShape))
            }
        }
    }
}

@Composable
private fun WorkspaceRail(workspaces: List<WorkspaceSummary>, onSelect: (String) -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier
            .clip(RoundedCornerShape(10.dp))
            .background(colors.surfaceContainerHigh.copy(alpha = 0.7f))
            .padding(horizontal = 4.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        for (ws in workspaces) {
            val h = when {
                ws.focused -> 22.dp
                ws.connected -> 11.dp
                else -> 6.dp
            }
            val color = when {
                ws.focused -> colors.primary
                ws.attention > 0 -> colors.tertiary
                ws.connected -> colors.onSurfaceVariant
                else -> colors.outline
            }
            Box(
                Modifier
                    .size(width = 5.dp, height = h)
                    .clip(RoundedCornerShape(3.dp))
                    .background(color)
                    .clickable(role = Role.Button) { onSelect(ws.id) }
                    .semantics { contentDescription = "Workspace ${ws.name}" }
            )
        }
    }
}

@Composable
fun StatusDot(ws: WorkspaceSummary, sizeDp: Int = 7) {
    val colors = MaterialTheme.colorScheme
    val color = statusDotColor(ws, colors.primary, colors.onTertiaryContainer, colors.error, colors.outline)
    Box(Modifier.size(sizeDp.dp).background(color, CircleShape))
}

internal fun statusDotColor(ws: WorkspaceSummary, busy: Color, connected: Color, error: Color, off: Color): Color = when (ws.status.phase) {
    is VmPhase.Running -> connected
    is VmPhase.Failed, is VmPhase.Refused -> error
    VmPhase.Starting, VmPhase.Booting, VmPhase.AgentLate, VmPhase.Stopping -> busy
    VmPhase.Stopped -> if (ws.watched) busy.copy(alpha = 0.7f) else off
}

fun workspaceSubtitle(ws: WorkspaceSummary): String = when {
    ws.status.phase is VmPhase.Running -> when (ws.pages) {
        0 -> if (ws.local) "Running" else "Connected"
        1 -> "1 page"
        else -> "${ws.pages} pages"
    }

    ws.status.phase != VmPhase.Stopped -> ws.status.short

    ws.watchDetail != null -> ws.watchDetail!!

    else -> if (ws.local) "Stopped" else "Disconnected"
}

private const val PEEK_ALPHA = 0.82f
private const val PEEK_RESERVE_DP = 56f
private const val HEADER_GAP_DP = 28f
private const val MAX_PREVIEW_PILLS = 2
