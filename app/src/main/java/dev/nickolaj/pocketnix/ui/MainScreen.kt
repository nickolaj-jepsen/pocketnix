package dev.nickolaj.pocketnix.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.nickolaj.pocketnix.Verdict
import dev.nickolaj.pocketnix.Vm
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.TabEntry
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.Draw
import dev.nickolaj.pocketnix.coreui.PagedMenu
import dev.nickolaj.pocketnix.coreui.TabSurface
import dev.nickolaj.pocketnix.coreui.toAction

@Composable
fun MainScreen(vm: Vm) {
    val ui = vm.ui
    val state by vm.state.collectAsState()
    val status by vm.status.collectAsState()
    val guest by vm.active.guest.collectAsState()
    val guests by vm.guests.collectAsState()
    val banners by ui.banners.collectAsState()
    val statusEntries by ui.statusEntries.collectAsState()
    val tabs by ui.tabEntries.collectAsState()
    val dialogs by ui.dialogs.collectAsState()
    val prompts by ui.requirements.collectAsState()
    val verdict by vm.readiness.verdict.collectAsState()
    val missing = verdict.unmet
    val steps = (verdict as? Verdict.NeedsSetup)?.steps.orEmpty()

    // A dialog lasts as long as the screen it opened on.
    DisposableEffect(ui) { onDispose { ui.dialogs.value.forEach { it.dismiss() } } }
    LifecycleResumeEffect(Unit) {
        vm.readiness.check()
        onPauseOrDispose {}
    }

    for (d in dialogs) key(d.id) { d.content.Draw() }

    val running = state.up()
    Column(
        Modifier
            .fillMaxSize()
            // The theme's background is the terminal's, so it frames the terminal.
            .background(MaterialTheme.colorScheme.background)
            .safeDrawingPadding()
            .imePadding()
    ) {
        StatusBar(
            status = statusText(status).let { if (guests.size > 1) "${guest.name} · $it" else it },
            running = running,
            connects = guest !is GuestRecord.Local,
            canStart = missing.isEmpty(),
            onStart = { vm.start() },
            onStop = vm.appUi::askStop,
            onStatus = vm.appUi::showStatus,
            entries = statusEntries,
            onMenu = { vm.readiness.check() }
        ) {
            // Built during composition: a throw here would kill the app and the VM.
            guard("building the ⋮ menu", emptyList()) { ui.menu() }
        }
        for (b in banners) BannerLine(b)
        val requirementsShow = showsRequirements(status.phase, missing)
        if (requirementsShow) {
            val listed = prompts.filter { it.text.isNotEmpty() }
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp)) {
                if (steps.isNotEmpty()) {
                    SetupSteps(steps, prompts)
                } else {
                    if (listed.isNotEmpty()) Requirements(listed)
                    for (p in prompts) p.content?.let { key(p.requirement.id) { it.Draw() } }
                }
            }
        }
        TabRow(tabs)
        val shown = tabs.firstOrNull { it.selected }?.content as? TabSurface
        val surfaces = tabs.mapNotNull { it.content as? TabSurface }.distinctBy { it.key }
        // The prompts get the height and the surfaces give up focus, which would open the keyboard over them.
        // Zero height keeps a lasting surface composed; a TerminalView keeps its rows through it.
        Box(if (requirementsShow) Modifier.height(0.dp).fillMaxWidth() else Modifier.weight(1f).fillMaxWidth()) {
            // The lasting ones first: what's selected draws over them.
            for (s in surfaces.filter { it.lasting } + surfaces.filter { !it.lasting && it.key == shown?.key }) {
                key(s.key) { s.body(!requirementsShow && s.key == shown?.key) }
            }
        }
        if (!requirementsShow) shown?.let { key(it.key) { it.footer() } }
    }
}

@Composable
private fun TabRow(entries: List<TabEntry>) {
    val scroll = rememberScrollState()
    Row(
        Modifier.fillMaxWidth().fadingEdges(scroll).horizontalScroll(scroll).padding(horizontal = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        for (e in entries) {
            if (e.content !is TabSurface) {
                e.content.Draw()
                continue
            }
            var menuOpen by remember(e.id) { mutableStateOf(false) }
            Box {
                TabChip(
                    mark = e.mark,
                    markDescription = e.markDescription,
                    title = e.title,
                    selected = e.selected,
                    onSelect = { guard("selecting tab ${e.id}", e.select) },
                    onLongPress = { menuOpen = true },
                    onClose = e.close?.let { close -> { guard("closing tab ${e.id}", close) } }
                )
                PagedMenu(menuOpen, onDismiss = { menuOpen = false }) { guard("building the tab menu", emptyList()) { e.menu().map { it.toAction() } } }
            }
        }
    }
}

@Composable
private fun TabChip(
    mark: String,
    markDescription: String,
    title: String,
    selected: Boolean,
    onSelect: () -> Unit,
    onClose: (() -> Unit)?,
    onLongPress: (() -> Unit)? = null
) {
    val foreground = LocalContentColor.current
    Row(
        Modifier
            .background(if (selected) foreground.copy(alpha = 0.18f) else Color.Transparent, RoundedCornerShape(6.dp))
            .height(IntrinsicSize.Min)
    ) {
        // Select and close are sibling targets: Compose grows a small clickable to the minimum touch
        // target over its parent, so a × inside the chip's own clickable took most of a short chip.
        Row(
            Modifier
                .fillMaxHeight()
                .combinedClickable(role = Role.Tab, onLongClickLabel = "Tab menu", onLongClick = onLongPress, onClick = onSelect)
                .clearAndSetSemantics {
                    contentDescription = listOf(title, markDescription).filter { it.isNotEmpty() }.joinToString(", ")
                    this.selected = selected
                }
                .padding(start = 10.dp, end = if (onClose != null) 4.dp else 10.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (mark.isNotEmpty()) Text(mark, color = foreground, fontSize = 10.sp)
            Text(title, color = foreground.copy(alpha = if (selected) 1f else 0.7f), fontSize = 13.sp, maxLines = 1)
        }
        if (onClose != null) {
            // A finger-sized target, not a 13sp glyph.
            Box(
                Modifier
                    .fillMaxHeight()
                    .clickable(role = Role.Button, onClick = onClose)
                    .clearAndSetSemantics { contentDescription = "Close $title" }
                    .padding(start = 6.dp, end = 10.dp),
                contentAlignment = Alignment.Center
            ) {
                Text("×", color = foreground.copy(alpha = 0.7f), fontSize = 18.sp)
            }
        }
    }
}

/** Fades whichever ends of a horizontally scrolled row have more past them, so a cut-off tab reads as one. */
private fun Modifier.fadingEdges(scroll: ScrollState): Modifier = this
    .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
    .drawWithContent {
        drawContent()
        val edge = FADE_EDGE.toPx().coerceAtMost(size.width / 2)
        if (scroll.canScrollBackward) {
            drawRect(Brush.horizontalGradient(listOf(Color.Transparent, Color.Black), startX = 0f, endX = edge), blendMode = BlendMode.DstIn)
        }
        if (scroll.canScrollForward) {
            drawRect(Brush.horizontalGradient(listOf(Color.Black, Color.Transparent), startX = size.width - edge, endX = size.width), blendMode = BlendMode.DstIn)
        }
    }

private val FADE_EDGE = 24.dp
