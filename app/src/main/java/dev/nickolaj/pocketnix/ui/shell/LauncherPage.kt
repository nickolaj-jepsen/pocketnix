package dev.nickolaj.pocketnix.ui.shell

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.nickolaj.pocketnix.ACTION_TRY_AGAIN
import dev.nickolaj.pocketnix.Vm
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.Light
import dev.nickolaj.pocketnix.core.UiAction
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.WorkspaceSummary
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.core.requireFeature
import dev.nickolaj.pocketnix.coreui.Glyph
import dev.nickolaj.pocketnix.coreui.chevronGlyph
import dev.nickolaj.pocketnix.coreui.powerGlyph
import dev.nickolaj.pocketnix.coreui.terminalGlyph
import dev.nickolaj.pocketnix.gui.GuiFeature
import dev.nickolaj.pocketnix.gui.LauncherList
import dev.nickolaj.pocketnix.gui.desktopApps
import dev.nickolaj.pocketnix.gui.pinApp
import dev.nickolaj.pocketnix.managed.MENU_CONFIGURE
import dev.nickolaj.pocketnix.switchBlocker
import dev.nickolaj.pocketnix.terminal.TerminalFeature
import dev.nickolaj.pocketnix.ui.ActionButton
import dev.nickolaj.pocketnix.ui.BannerLine
import dev.nickolaj.pocketnix.ui.GuestNeeds
import dev.nickolaj.pocketnix.ui.NO_MACHINE

/** The strip's last page: the guest's state and what it needs, new terminals, and the guest's apps. */
@Composable
internal fun LauncherPage(vm: Vm, modifier: Modifier = Modifier) {
    val currentSession by vm.currentSession.collectAsState()
    val gui = currentSession.parts.gui
    val session = gui.session
    val context = LocalContext.current
    val status by vm.status.collectAsState()
    val guest by vm.active.guest.collectAsState()
    val workspaces by vm.workspaces.collectAsState()
    val noHost by vm.noHost.collectAsState()
    val capabilities by vm.active.capabilities.collectAsState()
    val verdict by vm.readiness.verdict.collectAsState()
    val prompts by vm.ui.requirements.collectAsState()
    val banners by vm.ui.banners.collectAsState()
    val config by currentSession.control.config.collectAsState()
    val ready by session.ready.collectAsState()
    val backend by gui.backends.active.collectAsState()
    val revision by session.catalog.revision.collectAsState()
    val openings by currentSession.appOpener.openings.collectAsState()
    val told by currentSession.appOpener.told.collectAsState()
    val setup by currentSession.parts.managed.setup.collectAsState()
    val strip = currentSession.strip.strip.collectAsState()
    val inFront by remember { derivedStateOf { strip.value.focus == Focus.Launcher } }
    val entries by vm.ui.menuEntries.collectAsState()
    val listed = remember(session, revision) { session.catalog.apps.any { !it.noDisplay } }
    val choice by gui.managedGuest.desktopApps.collectAsState(null)
    // Before the agent sends a config, the app's own selections say so.
    val managed = config?.managedFlake != null || (config == null && choice != null)
    // The last config is kept for the phone's VM alone.
    val apps = desktopApps(config, choice, had = guest !is GuestRecord.Local || vm.active.forLocal.guestGui)
    val openSwitch = entries.firstOrNull { it.id == MENU_CONFIGURE && it.enabled }?.let { UiAction(it.label, it.run) }
    val header = launcherHeader(guest.name, status, verdict.unmet, apps, ready, managed, openSwitch, listed, desktopOnly = backend.launcher == null, banners, openings)
    val console = { vm.appUi.showConsole() }.takeIf { capabilities.console }
    val list = rememberLazyListState()

    // A grant or a pushed disk tells nobody.
    LifecycleResumeEffect(vm) {
        guard("launcher: readiness") { vm.readiness.check() }
        onPauseOrDispose {}
    }
    LaunchedEffect(told) { if (told > 0) list.animateScrollToItem(0) }

    Surface(modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        LauncherList(
            gui = session,
            guest = gui.managedGuest,
            packages = config?.managedFlake != null && status.phase is VmPhase.Running,
            note = header.note,
            noteAction = header.noteAction,
            inFront = inFront,
            open = { app, action, newWindow -> currentSession.appOpener.open(app, action, newWindow) },
            pin = { app -> pinApp(context, session, app) },
            runInTab = { command -> guard("launcher: run $command") { gui.runInTab(command) } },
            modifier = Modifier.fillMaxSize().padding(16.dp),
            list = list
        ) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                if (noHost) {
                    Text(NO_MACHINE, style = MaterialTheme.typography.titleMedium)
                } else {
                    GuestLine(
                        name = guest.name,
                        header = header,
                        animated = inFront,
                        workspaces = workspaces,
                        onSwitch = { id -> vm.appUi.switchTo(id) },
                        onHosts = { vm.appUi.showGuests() },
                        onOpen = { vm.appUi.showHost() },
                        onStop = { vm.appUi.askStop() }
                    )
                }
                GuestActions(header, inFront, { vm.start() }, { vm.appUi.askStop() }, console)
                if (header.banners.isNotEmpty()) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { for (b in header.banners) BannerLine(b) }
                if (header.needs) Column { GuestNeeds(verdict, prompts, connectBlocked = switchBlocker(setup), onConnect = vm.appUi::addMachine) }
                if (header.terminals) {
                    NewTerminal(config?.profiles?.map { it.name }.orEmpty()) { profile -> vm.features.requireFeature<TerminalFeature>().openTabToType(profile) }
                }
                for (l in header.launches) LaunchProgress(l, inFront, { vm.appOpener.retry(l.id) }, { vm.appOpener.close(l.id) })
            }
        }
    }
}

/** The guest's [name] and state: opens a 1-tap host switcher when multiple hosts exist, or its page directly for a single host. */
@Composable
private fun GuestLine(
    name: String,
    header: LauncherHeader,
    animated: Boolean,
    workspaces: List<WorkspaceSummary>,
    onSwitch: (String) -> Unit,
    onHosts: () -> Unit,
    onOpen: () -> Unit,
    onStop: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val dotAlpha = if (header.light == Light.BUSY && animated) {
        val pulse = rememberInfiniteTransition(label = "guestPulse")
        pulse.animateFloat(
            initialValue = 1f,
            targetValue = 0.25f,
            animationSpec = infiniteRepeatable(tween(700), RepeatMode.Reverse),
            label = "guestDotAlpha"
        ).value
    } else {
        1f
    }
    val multi = workspaces.size > 1
    var switcherOpen by remember { mutableStateOf(false) }
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp), color = colors.surfaceContainerLow) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable(onClickLabel = if (multi) "Switch host" else "Open its page") {
                            if (multi) switcherOpen = true else guard("opening the host's page", onOpen)
                        }
                        .heightIn(min = 56.dp)
                        .padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    StatusDot(header.light, Modifier.alpha(dotAlpha), sizeDp = 10)
                    Column(Modifier.weight(1f)) {
                        Text(name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            header.status,
                            Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            color = colors.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Canvas(Modifier.size(18.dp)) { chevronGlyph(colors.onSurfaceVariant, if (multi) 180f else 90f) }
                }
                if (multi) {
                    DropdownMenu(switcherOpen, { switcherOpen = false }) {
                        for (ws in workspaces) {
                            DropdownMenuItem(
                                text = {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        StatusDot(ws.status.light, sizeDp = 8)
                                        Column(Modifier.weight(1f)) {
                                            Text(ws.name, fontWeight = if (ws.focused) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text(workspaceSubtitle(ws), color = colors.onSurfaceVariant, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                    }
                                },
                                onClick = {
                                    switcherOpen = false
                                    if (!ws.focused) guard("launcher: switch ${ws.id}") { onSwitch(ws.id) }
                                }
                            )
                        }
                        HorizontalDivider()
                        DropdownMenuItem(
                            text = { Text("$name's page", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            onClick = {
                                switcherOpen = false
                                guard("opening the host's page", onOpen)
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Hosts") },
                            onClick = {
                                switcherOpen = false
                                guard("opening hosts", onHosts)
                            }
                        )
                    }
                }
            }
            val stop = header.stop
            if (stop != null && header.light == Light.ON) {
                IconButton({ guard("launcher: $stop", onStop) }, Modifier.size(48.dp).semantics { contentDescription = stop }) { Glyph { powerGlyph(it) } }
            }
        }
    }
}

/** What there is to do about a guest that isn't running. */
@Composable
private fun GuestActions(header: LauncherHeader, animated: Boolean, onStart: () -> Unit, onStop: () -> Unit, console: (() -> Unit)?) {
    if (header.light == Light.ON) return
    header.failure?.let {
        Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.errorContainer) {
            Column {
                Text(it, Modifier.padding(horizontal = 16.dp, vertical = 14.dp), fontSize = 15.sp, lineHeight = 21.sp)
                for (a in header.failureActions) ActionButton(a, LocalContentColor.current, Modifier.align(Alignment.End).padding(end = 8.dp))
            }
        }
    }
    if (header.light == Light.BUSY) Progress(animated)
    val start = header.start
    val stop = header.stop
    // The console says more only of a start that was tried.
    val showsConsole = console != null && header.light != Light.OFF
    if (start == null && stop == null && !showsConsole) return
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (start != null) BigButton(start, Modifier.weight(1f), { powerGlyph(it) }, onClick = onStart)
        if (console != null && showsConsole) BigButton("Console", Modifier.weight(1f), { terminalGlyph(it) }, quiet = true, onClick = console)
        if (stop != null) BigButton(stop, Modifier.weight(1f), { powerGlyph(it) }, quiet = true, onClick = onStop)
    }
}

/** An endless bar, still while nobody sees it: this page is composed behind the others too. */
@Composable
private fun Progress(animated: Boolean) {
    val modifier = Modifier.fillMaxWidth()
    if (animated) LinearProgressIndicator(modifier) else LinearProgressIndicator({ 0f }, modifier)
}

@Composable
private fun NewTerminal(profiles: List<String>, open: (profile: String?) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    fun run(profile: String?) = guard("launcher: new terminal") { open(profile) }
    Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        val picks = profiles.size > 1
        val shape = if (picks) RoundedCornerShape(topStart = 28.dp, bottomStart = 28.dp, topEnd = 6.dp, bottomEnd = 6.dp) else BIG_SHAPE
        BigButton("New terminal", Modifier.weight(1f), { terminalGlyph(it) }, shape = shape) { run(null) }
        if (!picks) return@Row
        Box {
            Button(
                onClick = { menu = true },
                modifier = Modifier.size(56.dp).semantics { contentDescription = "Pick a profile" },
                shape = RoundedCornerShape(topStart = 6.dp, bottomStart = 6.dp, topEnd = 28.dp, bottomEnd = 28.dp),
                contentPadding = PaddingValues(0.dp)
            ) { Glyph { chevronGlyph(it, degrees = 180f) } }
            DropdownMenu(menu, { menu = false }) {
                for (p in profiles) {
                    DropdownMenuItem({ Text(p) }, {
                        menu = false
                        run(p)
                    })
                }
            }
        }
    }
}

/** An app on its way, with what there is to do about it. */
@Composable
private fun LaunchProgress(line: LaunchLine, animated: Boolean, onRetry: () -> Unit, onClose: () -> Unit) {
    val s = line.status
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.padding(start = 16.dp, top = 12.dp, end = 8.dp, bottom = 4.dp)) {
            Text(line.app, fontSize = 16.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(s.text, Modifier.padding(end = 8.dp).semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
            if (!s.failed && !line.waits) Box(Modifier.padding(top = 12.dp, end = 8.dp)) { Progress(animated) }
            Row(Modifier.align(Alignment.End)) {
                TextButton(onClick = onClose) { Text(if (s.failed) "Close" else "Cancel") }
                if (s.failed && s.canRetry) TextButton(onClick = onRetry) { Text(ACTION_TRY_AGAIN) }
            }
        }
    }
}

private val BIG_SHAPE = RoundedCornerShape(28.dp)

@Composable
private fun BigButton(
    label: String,
    modifier: Modifier,
    glyph: DrawScope.(Color) -> Unit,
    /** Beside a button that matters more, or in place of one. */
    quiet: Boolean = false,
    shape: Shape = BIG_SHAPE,
    onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Button(
        onClick = { guard("launcher: $label", onClick) },
        modifier = modifier.heightIn(min = 56.dp),
        shape = shape,
        colors = if (quiet) ButtonDefaults.buttonColors(colors.surfaceContainerHigh, colors.onSurface) else ButtonDefaults.buttonColors(),
        // Two that share a narrow row keep their labels whole.
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        content = { ButtonLabel(label, glyph) }
    )
}

@Composable
private fun RowScope.ButtonLabel(label: String, glyph: DrawScope.(Color) -> Unit) {
    Glyph(glyph)
    Text(label, Modifier.weight(1f, fill = false).padding(start = 10.dp), fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
}
