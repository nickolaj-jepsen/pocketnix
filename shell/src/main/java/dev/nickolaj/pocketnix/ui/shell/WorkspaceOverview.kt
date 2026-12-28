package dev.nickolaj.pocketnix.ui.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.WorkspaceSummary
import kotlin.math.roundToInt

/**
 * Niri-style vertical workspace chrome in the overview when more than one host exists:
 * - Peeking previous host workspace strip above the active strip (tap to switch)
 * - Active host pill right over the active strip
 * - Peeking next host workspace strip below the active strip, above [OverviewPane] (tap to switch)
 *
 * Each covers some of the room beside the cards, so a vertical drag on it is [onDrag]'s and [onRelease]'s as one there is.
 */
@Composable
internal fun WorkspaceOverview(
    workspaces: List<WorkspaceSummary>,
    cardsTopPx: Int,
    cardsBottomPx: Int,
    availHeightPx: Int,
    offsetPx: Float,
    opacity: Float,
    onSelect: (String) -> Unit,
    onOpenHosts: () -> Unit,
    onDrag: (dy: Float) -> Unit,
    onRelease: (dy: Float, vy: Float) -> Unit,
    modifier: Modifier = Modifier
) {
    if (workspaces.size <= 1 || opacity <= 0.01f) return
    val currentIndex = workspaces.indexOfFirst { it.focused }.coerceAtLeast(0)
    val current = workspaces[currentIndex]
    val previous = workspaces.getOrNull(currentIndex - 1)
    val next = workspaces.getOrNull(currentIndex + 1)
    val density = LocalDensity.current
    val pxPerDp = density.density
    val captionPx = StripCaptions.ROOM_DP * pxPerDp
    val topRoomPx = (cardsTopPx - captionPx).coerceAtLeast(0f)
    val paneTopPx = (availHeightPx - PANE_DP * pxPerDp).coerceAtLeast(cardsBottomPx.toFloat())
    val bottomRoomPx = (paneTopPx - cardsBottomPx).coerceAtLeast(0f)
    val hasTopPeekRoom = topRoomPx >= MIN_TOP_PEEK_ROOM_DP * pxPerDp
    val hasBottomPeekRoom = bottomRoomPx >= MIN_BOTTOM_PEEK_ROOM_DP * pxPerDp
    val showTopPeek = previous != null && hasTopPeekRoom

    // The theme's line height is more than the rows have.
    val text = LocalTextStyle.current.copy(lineHeight = 1.2.em)
    Box(modifier.fillMaxSize().graphicsLayer { alpha = opacity }) {
        // Peeking previous workspace at the top edge, sliding with [offsetPx].
        if (previous != null && hasTopPeekRoom) {
            Box(
                Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 2.dp)
                    .dragsHosts(onDrag, onRelease)
                    .graphicsLayer { translationY = offsetPx }
            ) {
                ProvideTextStyle(text) { PeekingWorkspaceRow(previous, onClick = { onSelect(previous.id) }) }
            }
        }

        // Active host pill right above the zoomed cards' captions; tap to manage hosts.
        val headerHeightPx = ACTIVE_HEADER_DP * pxPerDp
        val headerY = (topRoomPx - headerHeightPx - 2f * pxPerDp)
            .coerceAtLeast(if (showTopPeek) (PEEK_ROW_DP + 4f) * pxPerDp else 2f * pxPerDp)
        Box(
            Modifier
                .align(Alignment.TopCenter)
                .offset { IntOffset(0, headerY.roundToInt()) }
                .dragsHosts(onDrag, onRelease)
                .graphicsLayer { translationY = offsetPx }
        ) {
            ProvideTextStyle(text) { ActiveWorkspaceHeader(current, onClick = onOpenHosts) }
        }

        // Peeking next workspace centered in the free space between the zoomed cards and [OverviewPane].
        if (next != null && hasBottomPeekRoom) {
            val nextY = cardsBottomPx + ((bottomRoomPx - PEEK_ROW_DP * pxPerDp) / 2f).coerceAtLeast(4f * pxPerDp)
            Box(
                Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .offset { IntOffset(0, nextY.roundToInt()) }
                    .padding(horizontal = 24.dp)
                    .dragsHosts(onDrag, onRelease)
                    .graphicsLayer { translationY = offsetPx }
            ) {
                ProvideTextStyle(text) { PeekingWorkspaceRow(next, onClick = { onSelect(next.id) }) }
            }
        }
    }
}

/** Has to come before what moves with the drag, or the finger's way would be measured from there. */
@Composable
private fun Modifier.dragsHosts(onDrag: (dy: Float) -> Unit, onRelease: (dy: Float, vy: Float) -> Unit): Modifier {
    val way = remember { floatArrayOf(0f) }
    val state = rememberDraggableState {
        way[0] += it
        onDrag(way[0])
    }
    return draggable(state, Orientation.Vertical, onDragStarted = { way[0] = 0f }, onDragStopped = { vy -> onRelease(way[0], vy) })
}

@Composable
private fun ActiveWorkspaceHeader(ws: WorkspaceSummary, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        Modifier
            .height(ACTIVE_HEADER_DP.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable(role = Role.Button, onClickLabel = "Manage hosts", onClick = onClick),
        shape = RoundedCornerShape(14.dp),
        color = colors.surfaceContainerHigh.copy(alpha = 0.92f),
        contentColor = colors.onSurface
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp),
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
            .height(PEEK_ROW_DP.dp)
            .alpha(PEEK_ALPHA)
            .clip(RoundedCornerShape(14.dp))
            .clickable(role = Role.Button, onClickLabel = "Switch to ${ws.name}", onClick = onClick),
        shape = RoundedCornerShape(14.dp),
        color = colors.surfaceContainerHigh,
        contentColor = colors.onSurface
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            StatusDot(ws)
            Text(ws.name, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("·", color = colors.onSurfaceVariant, fontSize = 11.sp)
            Text(workspaceSubtitle(ws), Modifier.weight(1f), color = colors.onSurfaceVariant, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            // Compact miniature preview pills of open pages on this host.
            val shown = ws.pageTitles.take(MAX_PREVIEW_PILLS)
            if (shown.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    for (t in shown) {
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(colors.surfaceContainerHighest)
                                .padding(horizontal = 5.dp, vertical = 2.dp)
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

private const val PEEK_ALPHA = 0.85f
private const val PEEK_ROW_DP = 30f
private const val ACTIVE_HEADER_DP = 24f
private const val MIN_TOP_PEEK_ROOM_DP = 54f
private const val MIN_BOTTOM_PEEK_ROOM_DP = 34f
private const val MAX_PREVIEW_PILLS = 2
