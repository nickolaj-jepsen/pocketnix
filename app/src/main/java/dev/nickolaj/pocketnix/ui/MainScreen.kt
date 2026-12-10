package dev.nickolaj.pocketnix.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.nickolaj.pocketnix.Vm
import dev.nickolaj.pocketnix.core.Banner
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.MenuEntry
import dev.nickolaj.pocketnix.core.Requirement
import dev.nickolaj.pocketnix.core.RequirementPrompt
import dev.nickolaj.pocketnix.core.TabEntry
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.Draw
import dev.nickolaj.pocketnix.coreui.MenuAction
import dev.nickolaj.pocketnix.coreui.PagedMenu
import dev.nickolaj.pocketnix.coreui.TabSurface
import dev.nickolaj.pocketnix.coreui.toAction

@Composable
fun MainScreen(vm: Vm) {
    val ui = vm.ui
    val state by vm.state.collectAsState()
    val phase by vm.phase.collectAsState()
    val guest by vm.active.guest.collectAsState()
    val guests by vm.guests.collectAsState()
    val banners by ui.banners.collectAsState()
    val statusEntries by ui.statusEntries.collectAsState()
    val tabs by ui.tabEntries.collectAsState()
    val dialogs by ui.dialogs.collectAsState()
    val prompts by ui.requirements.collectAsState()
    val steps by vm.appUi.setupSteps.collectAsState()
    val missing = prompts.map { it.requirement }

    // A dialog lasts as long as the screen it opened on.
    DisposableEffect(ui) { onDispose { ui.dialogs.value.forEach { it.dismiss() } } }
    LifecycleResumeEffect(Unit) {
        vm.appUi.checkRequirements()
        onPauseOrDispose {}
    }

    for (d in dialogs) key(d.id) { d.content.Draw() }

    val running = state == VmState.Running || state == VmState.Starting
    Column(
        Modifier
            .fillMaxSize()
            // The theme's background is the terminal's, so it frames the terminal.
            .background(MaterialTheme.colorScheme.background)
            .safeDrawingPadding()
            .imePadding()
    ) {
        StatusBar(
            status = statusText(phase, guest is GuestRecord.Local).let { if (guests.size > 1) "${guest.name} · $it" else it },
            running = running,
            connects = guest !is GuestRecord.Local,
            canStart = missing.isEmpty(),
            onStart = { vm.start() },
            onStop = vm.appUi::askStop,
            onStatus = vm.appUi::showStatus,
            entries = statusEntries,
            onMenu = vm.appUi::checkRequirements
        ) {
            // Built during composition: a throw here would kill the app and the VM.
            guard("building the ⋮ menu", emptyList()) { ui.menu() }
        }
        for (b in banners) BannerLine(b)
        val requirementsShow = showsRequirements(phase, missing)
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

/** Whether the requirements and the setup form show: while [missing] has any and the VM is off, a failed start included. */
internal fun showsRequirements(phase: VmPhase, missing: List<Requirement>): Boolean = missing.isNotEmpty() && phase.off

/** The status bar's line for [phase], of a guest the phone [boots] or only connects to. */
internal fun statusText(phase: VmPhase, boots: Boolean = true): String = when (phase) {
    VmPhase.Stopping -> "Stopping…"
    VmPhase.Stopped -> "Stopped"
    is VmPhase.Failed -> "Failed: ${phase.message}"
    VmPhase.Starting -> if (boots) "Starting…" else "Connecting…"
    is VmPhase.Running -> "Running · ${phase.host ?: "guest"}"
    is VmPhase.Refused -> "Agent refused: ${phase.reason}"
    VmPhase.AgentLate -> if (boots) "Booting (no agent yet)" else "Can't reach the agent"
    VmPhase.Booting -> if (boots) "Booting (waiting for the agent)" else "Waiting for the agent"
}

@Composable
private fun StatusBar(
    status: String,
    running: Boolean,
    /** The guest is another machine: Start and Stop make and end a connection. */
    connects: Boolean,
    canStart: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    /** The status line was tapped: it opens the state in full. */
    onStatus: () -> Unit,
    /** The buttons left of the ⋮ menu. */
    entries: List<MenuEntry>,
    /** The ⋮ menu is about to open. */
    onMenu: () -> Unit,
    /** The ⋮ menu, read when it opens. */
    menu: () -> List<MenuAction>
) {
    var menuOpen by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            status,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .clickable(onClickLabel = "Show details") { guard("opening the status", onStatus) }
                .padding(vertical = 8.dp)
                .semantics { liveRegion = LiveRegionMode.Polite }
        )
        for (e in entries) TextButton(onClick = { guard(e.label) { e.run() } }) { Text(e.label) }
        Box {
            // A TextButton tints its text with the accent; the menu glyph stays the text colour.
            TextButton(onClick = {
                onMenu()
                menuOpen = true
            }) { Text("⋮", color = MaterialTheme.colorScheme.onBackground, modifier = Modifier.semantics { contentDescription = "More options" }) }
            PagedMenu(menuOpen, onDismiss = { menuOpen = false }, items = menu)
        }
        if (running) {
            OutlinedButton(onClick = onStop) { Text(if (connects) "Disconnect" else "Stop") }
        } else {
            Button(onClick = onStart, enabled = canStart) { Text(if (connects) "Connect" else "Start") }
        }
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

@Composable
private fun BannerLine(b: Banner) {
    val color = LocalContentColor.current.copy(alpha = 0.8f)
    val overflow = if (b.maxLines == Int.MAX_VALUE) TextOverflow.Clip else TextOverflow.Ellipsis
    val announced = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
    if (b.actions.isEmpty()) {
        Text(b.text, color = color, fontSize = 12.sp, maxLines = b.maxLines, overflow = overflow, modifier = announced.padding(horizontal = 8.dp))
        return
    }
    Row(announced.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(b.text, color = color, fontSize = 12.sp, maxLines = b.maxLines, overflow = overflow, modifier = Modifier.weight(1f))
        for (a in b.actions) TextButton(onClick = { guard(a.label) { a.run() } }) { Text(a.label) }
    }
}

@Composable
private fun Requirements(prompts: List<RequirementPrompt>, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Before the VM can start:", style = MaterialTheme.typography.titleMedium)
        for (p in prompts) {
            Text("✗ ${p.text}")
            p.fix?.let { fix -> TextButton(onClick = { guard(fix.label) { fix.run() } }) { Text(fix.label) } }
        }
        Spacer(Modifier.padding(4.dp))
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

/**
 * The first screen as numbered [steps], met ones ticked, each unmet one with
 * its prompt from [prompts]: an adb command to copy, a fix, or a feature's
 * form. A prompt for no step follows them.
 */
@Composable
private fun SetupSteps(steps: List<Requirement>, prompts: List<RequirementPrompt>) {
    val byId = prompts.associateBy { it.requirement.id }
    val current = steps.indexOfFirst { !it.satisfied }
    val firstCommand = steps.indexOfFirst { !it.satisfied && it.command }
    val dim = LocalContentColor.current.copy(alpha = 0.7f)
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text("Set up pocketnix", style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
            Text("${steps.count { it.satisfied }} of ${steps.size} done", color = dim, fontSize = 13.sp)
        }
        steps.forEachIndexed { i, step ->
            val prompt = byId[step.id]
            Step(i + 1, step.title.ifEmpty { step.fix }, done = step.satisfied, current = i == current) {
                if (step.satisfied) return@Step
                if (i == firstCommand) {
                    Text(
                        "Android lets only adb grant this. Run it from a computer with the phone connected, or let pocketnix provision run it for you.",
                        color = dim,
                        fontSize = 13.sp
                    )
                }
                when {
                    step.command -> CommandBlock(step.fix)
                    prompt != null && prompt.text.isNotEmpty() -> Text(prompt.text, fontSize = 14.sp)
                    prompt?.content == null -> Text(step.fix, fontSize = 14.sp)
                }
                prompt?.fix?.let { fix -> TextButton(onClick = { guard(fix.label) { fix.run() } }) { Text(fix.label) } }
                prompt?.content?.let { key(step.id) { it.Draw() } }
            }
        }
        for (p in prompts.filter { p -> steps.none { it.id == p.requirement.id } }) {
            if (p.text.isNotEmpty()) Text(p.text)
            p.content?.let { key(p.requirement.id) { it.Draw() } }
        }
    }
}

/** One of [SetupSteps]: its [number] or a tick, its [title], and below it [body]. */
@Composable
private fun Step(number: Int, title: String, done: Boolean, current: Boolean, body: @Composable () -> Unit) {
    val content = LocalContentColor.current
    val accent = MaterialTheme.colorScheme.primary
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(
            Modifier
                .size(28.dp)
                .background(if (done) accent else Color.Transparent, CircleShape)
                .border(1.5.dp, if (done || current) accent else content.copy(alpha = 0.3f), CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Text(
                if (done) "✓" else "$number",
                color = if (done) {
                    MaterialTheme.colorScheme.onPrimary
                } else if (current) {
                    accent
                } else {
                    content.copy(alpha = 0.6f)
                },
                fontSize = 13.sp
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.titleMedium,
                color = if (done) content.copy(alpha = 0.6f) else content,
                modifier = Modifier
                    .padding(top = 2.dp)
                    .clearAndSetSemantics { contentDescription = "Step $number, $title, ${if (done) "done" else "to do"}" }
            )
            body()
        }
    }
}

/** [command] to read, select or copy, for a computer's shell. */
@Composable
private fun CommandBlock(command: String) {
    val context = LocalContext.current
    val content = LocalContentColor.current
    Row(
        Modifier
            .fillMaxWidth()
            .background(content.copy(alpha = 0.08f), RoundedCornerShape(8.dp))
            .padding(start = 12.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        SelectionContainer(Modifier.weight(1f).padding(vertical = 6.dp)) {
            Text(command, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
        }
        TextButton(onClick = {
            context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("adb command", command))
        }) { Text("Copy") }
    }
}
