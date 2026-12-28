package dev.nickolaj.pocketnix.ui.shell

import android.os.SystemClock
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.absolutePadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.nickolaj.pocketnix.core.WindowEntry
import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.WindowKind
import dev.nickolaj.pocketnix.core.WorkspaceSummary
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.Glyph
import dev.nickolaj.pocketnix.coreui.WindowIcons
import dev.nickolaj.pocketnix.coreui.closeGlyph
import dev.nickolaj.pocketnix.coreui.gridGlyph
import dev.nickolaj.pocketnix.coreui.listGlyph
import dev.nickolaj.pocketnix.coreui.monitorGlyph
import dev.nickolaj.pocketnix.coreui.plusGlyph
import dev.nickolaj.pocketnix.coreui.swapGlyph
import dev.nickolaj.pocketnix.coreui.terminalGlyph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A window's page in the list of them. */
data class PageRow(
    val at: Focus,
    val key: WindowKey,
    val title: String,
    /** [WindowEntry.app]. */
    val app: String,
    /** A window there wants to be looked at. */
    val wants: Boolean,
    val current: Boolean,
    val closes: Boolean,
    /** [WindowEntry.onMonitor]. */
    val onMonitor: Boolean = false,
    /** It was used before the one in front. */
    val lastUsed: Boolean = false
) {
    /** What its marks tell the eye, for a screen reader; empty for none. */
    val state: String get() = listOfNotNull("Last used".takeIf { lastUsed }, "On the monitor".takeIf { onMonitor }, "Wants attention".takeIf { wants }).joinToString()
}

/** The pages of [strip] from left to right, but for the launcher. [entries] are its live windows', and [lastUsed] is the page that was used before. */
fun pageRows(strip: Strip, entries: Map<WindowKey, WindowEntry>, lastUsed: Focus? = strip.lastUsed): List<PageRow> = strip.shown.mapNotNull { column ->
    val key = column.current?.key ?: return@mapNotNull null
    val entry = entries[key]
    val at = Focus.On(column.id)
    PageRow(at, key, pageTitle(entry), entry?.app.orEmpty(), wanted(strip, entries, column) != null, at == strip.focus, entry?.close != null, entry?.onMonitor == true, at == lastUsed)
}

/** What the list of pages asks for. */
internal interface PageListActions {
    fun pick(at: Focus)

    /** Asks the window to close, which may ask the person. */
    fun close(key: WindowKey)

    fun newTerminal()

    /** [ShellHost.startEndedTerminals]. */
    fun startEnded() {}

    /** [ShellHost.closeEndedTerminals]. */
    fun closeEnded() {}

    fun switchWorkspace(id: String) {}

    fun openHosts() {}

    fun dismiss()
}

/**
 * All pages by name, over the rest of the shell down to where [place] has its lower edge: a tap beside them ends it. Drawn in
 * the shell, as a popup would close the keyboard and drop the bar from under it. What's under it says is nearest the thumb.
 * [lastUsed] is the page that was used before, on whichever host.
 */
@Composable
internal fun PageList(host: ShellHost, place: ListPlace, lastUsed: Spot?, actions: PageListActions) {
    val activeStrip by host.activeStrip.collectAsState()
    val strip by activeStrip.strip.collectAsState()
    val entries by activeStrip.entries.collectAsState()
    val workspaces by host.workspaces.collectAsState()
    val canNewTerminal by host.canNewTerminal.collectAsState()
    val ended by host.endedTerminals.collectAsState()
    val severalHosts = workspaces.stacked().size > 1
    val usedHere = lastUsed?.takeIf { it.host == activeStrip.host }?.at
    val rows = remember(strip, entries, usedHere) { pageRows(strip, entries, usedHere) }
    val act by rememberUpdatedState(actions)
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val state = rememberLazyListState(firstRow(rows.indexOfFirst { it.current }, with(density) { place.height.toDp() }.value, hosts = severalHosts, ended = ended > 0))
    val dismiss = { guard("pages: dismiss") { act.dismiss() } }
    val opened = remember { SystemClock.uptimeMillis() }
    val enter = remember { Animatable(0f) }
    LaunchedEffect(Unit) { enter.animateTo(1f, tween(LIST_ENTER_MS)) }
    val slidePx = with(density) { LIST_SLIDE_DP.dp.toPx() }

    val edges = with(density) { Modifier.absolutePadding(left = place.left.toDp(), right = place.right.toDp(), bottom = (place.bottom + place.clear).toDp()) }
    Box(Modifier.fillMaxSize().then(with(density) { Modifier.padding(bottom = place.bottom.toDp()) })) {
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer { alpha = enter.value }
                .background(SCRIM)
                .pointerInput(Unit) { detectTapGestures { dismiss() } }
                .semantics {
                    // A screen reader begins with the pages.
                    traversalIndex = 1f
                    contentDescription = "Close the list"
                    onClick { dismiss().let { true } }
                }
        )
    }
    Box(Modifier.fillMaxSize().then(edges), AbsoluteAlignment.BottomLeft) {
        Surface(
            Modifier
                .graphicsLayer {
                    alpha = enter.value
                    translationY = (1f - enter.value) * slidePx
                }
                .padding(MARGIN)
                .widthIn(max = MAX_WIDTH)
                .fillMaxWidth()
                .heightIn(max = with(density) { place.height.toDp() } - MARGIN * 2)
                .pointerInput(Unit) { deafUntil(opened + viewConfiguration.doubleTapTimeoutMillis) }
                .semantics { paneTitle = "Pages" },
            shape = RoundedCornerShape(24.dp),
            color = colors.surfaceContainerHigh,
            contentColor = colors.onSurface,
            shadowElevation = 6.dp
        ) {
            Column(Modifier.padding(8.dp)) {
                if (severalHosts) {
                    HostSwitcherRow(workspaces, lastUsed?.host, onPick = { act.switchWorkspace(it) }, onHosts = { act.openHosts() })
                    HorizontalDivider(Modifier.padding(vertical = 4.dp), color = colors.outlineVariant)
                }
                LazyColumn(Modifier.weight(1f, fill = false), state) { items(rows, key = { it.key.toString() }) { PageLine(it, host.icons, act) } }
                if (ended > 0) EndedLine(ended, canStart = canNewTerminal, act)
                if (rows.isNotEmpty()) HorizontalDivider(Modifier.padding(vertical = 4.dp), color = colors.outlineVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val fixed = Modifier.weight(1f)
                    FixedLine("New terminal", fixed, enabled = canNewTerminal, onClick = { act.newTerminal() }) { Glyph { plusGlyph(it) } }
                    FixedLine(PageHolder.LAUNCHER_TITLE, fixed, current = strip.focus == Focus.Launcher, onClick = { act.pick(Focus.Launcher) }) { Glyph { gridGlyph(it) } }
                }
            }
        }
    }
}

/**
 * Takes the touches that begin before [time] on the uptime clock: the second tap on a title that the list has come to cover.
 * Being there, it also has those between the rows, or a tap there would be one beside the list.
 */
private suspend fun PointerInputScope.deafUntil(time: Long) = awaitEachGesture {
    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
    if (down.uptimeMillis >= time) return@awaitEachGesture
    down.consume()
    do {
        val event = awaitPointerEvent(PointerEventPass.Initial)
        event.changes.forEach { it.consume() }
    } while (event.changes.any { it.pressed })
}

@Composable
private fun HostSwitcherRow(workspaces: List<WorkspaceSummary>, lastUsed: String?, onPick: (String) -> Unit, onHosts: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        LazyRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(workspaces, key = { it.id }) { ws ->
                val bg = if (ws.focused) colors.primaryContainer else colors.surfaceContainerHighest
                val fg = if (ws.focused) colors.onPrimaryContainer else colors.onSurface
                val used = ws.id == lastUsed && !ws.focused
                Row(
                    Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .background(bg)
                        .clickable(role = Role.Button) { guard("pages: host ${ws.id}") { onPick(ws.id) } }
                        .semantics {
                            selected = ws.focused
                            if (used) stateDescription = "Last used"
                        }
                        .heightIn(min = 36.dp)
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    StatusDot(ws.status.light, sizeDp = 6)
                    Text(ws.name, color = fg, fontSize = 13.sp, fontWeight = FontWeight.SemiBold.takeIf { ws.focused }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (used) Canvas(Modifier.size(14.dp)) { swapGlyph(fg) }
                    if (ws.pages > 0) {
                        Text("${ws.pages}", color = fg.copy(alpha = 0.7f), fontSize = 11.sp)
                    }
                    if (ws.attention > 0 && !ws.focused) {
                        Box(Modifier.size(6.dp).background(colors.primary, CircleShape))
                    }
                }
            }
        }
        IconButton(
            onClick = { guard("pages: hosts", onHosts) },
            modifier = Modifier.size(36.dp).semantics { contentDescription = "Hosts" }
        ) {
            CompositionLocalProvider(LocalContentColor provides colors.onSurfaceVariant) { Glyph { listGlyph(it) } }
        }
    }
}

@Composable
private fun PageLine(row: PageRow, icons: WindowIcons, actions: PageListActions) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().line(row.current), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier
                .weight(1f)
                .clickable(role = Role.Button) { guard("pages: pick") { actions.pick(row.at) } }
                .semantics {
                    selected = row.current
                    if (row.state.isNotEmpty()) stateDescription = row.state
                }
                .heightIn(min = LINE_HEIGHT)
                .padding(start = 12.dp, end = if (row.closes) 0.dp else 12.dp),
            Arrangement.spacedBy(12.dp),
            Alignment.CenterVertically
        ) {
            when (row.key.kind) {
                WindowKind.TERMINAL, WindowKind.CONSOLE -> Glyph { terminalGlyph(it) }
                WindowKind.WINDOW, WindowKind.DESKTOP -> AppIcon(icons, row.app)
            }
            Text(row.title, Modifier.weight(1f), fontSize = 15.sp, fontWeight = FontWeight.Medium.takeIf { row.current }, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (row.lastUsed) CompositionLocalProvider(LocalContentColor provides colors.onSurfaceVariant) { Glyph { swapGlyph(it) } }
            if (row.onMonitor) CompositionLocalProvider(LocalContentColor provides colors.onSurfaceVariant) { Glyph { monitorGlyph(it) } }
            if (row.wants) Box(Modifier.size(TICK_DOT.dp).background(colors.primary, CircleShape))
        }
        if (row.closes) {
            IconButton({ guard("pages: close") { actions.close(row.key) } }, Modifier.semantics { contentDescription = "Close ${row.title}" }) {
                CompositionLocalProvider(LocalContentColor provides colors.onSurfaceVariant) { Glyph { closeGlyph(it) } }
            }
        }
    }
}

/** The [count] terminals that ended, to deal with all at once. */
@Composable
private fun EndedLine(count: Int, canStart: Boolean, actions: PageListActions) {
    Row(Modifier.fillMaxWidth().heightIn(min = LINE_HEIGHT).padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("$count ended", Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        TextButton({ guard("pages: start the ended") { actions.startEnded() } }, enabled = canStart) { Text("Start all again") }
        TextButton({ guard("pages: close the ended") { actions.closeEnded() } }) { Text("Close ended") }
    }
}

/** [current] is null for a line that is no page. */
@Composable
private fun FixedLine(label: String, modifier: Modifier, current: Boolean? = null, enabled: Boolean = true, onClick: () -> Unit, icon: @Composable () -> Unit) {
    Row(
        modifier
            .line(current == true)
            .clickable(enabled, role = Role.Button) { guard("pages: $label", onClick) }
            .semantics { if (current != null) selected = current }
            .alpha(if (enabled) 1f else DISABLED)
            .heightIn(min = LINE_HEIGHT)
            .padding(horizontal = 12.dp),
        Arrangement.spacedBy(12.dp),
        Alignment.CenterVertically
    ) {
        icon()
        Text(label, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun Modifier.line(current: Boolean) = clip(RoundedCornerShape(16.dp)).background(if (current) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)

/** The icon of [app] by its id, or the one for any app until it's read and where there's none. */
@Composable
private fun AppIcon(icons: WindowIcons, app: String) {
    val revision by icons.revision.collectAsState()
    val icon by produceState<ImageBitmap?>(null, app, revision) {
        value = withContext(Dispatchers.IO) { guard("pages: an app's icon", null) { icons.loadBitmap(app)?.asImageBitmap() } }
    }
    val inside = Modifier.size(24.dp)
    val fallback = remember(icons) { icons.fallbackDrawable() }
    val drawn = icon
    when {
        drawn != null -> Image(drawn, null, inside)
        fallback != null -> androidx.compose.ui.viewinterop.AndroidView(factory = { android.widget.ImageView(it).apply { setImageDrawable(fallback) } }, modifier = inside)
    }
}

/** The row a list in [room] dp opens at, so that the [current] one, or -1, shows with some before it; the row of [hosts] and the line of [ended] terminals take of the room. */
internal fun firstRow(current: Int, room: Float, hosts: Boolean = false, ended: Boolean = false): Int {
    val around = AROUND_DP + (if (hosts) HOSTS_DP else 0) + if (ended) LINE_DP else 0
    val whole = ((room - around) / LINE_DP).toInt()
    return (current - ((whole - 1) / 2).coerceIn(0, ROWS_BEFORE)).coerceAtLeast(0)
}

/** How many pages stand over the current one at most when the list opens, if they don't all fit. */
private const val ROWS_BEFORE = 2
private const val DISABLED = 0.38f
private const val LINE_DP = 48

/** The list's last row, and all space around the rows. */
private const val AROUND_DP = 89

/** [HostSwitcherRow] and the line under it. */
private const val HOSTS_DP = 49
private val LINE_HEIGHT = LINE_DP.dp
private val MARGIN = 8.dp
private val MAX_WIDTH = 480.dp
private val SCRIM = Color.Black.copy(alpha = 0.32f)
private const val LIST_ENTER_MS = 160
private const val LIST_SLIDE_DP = 20
