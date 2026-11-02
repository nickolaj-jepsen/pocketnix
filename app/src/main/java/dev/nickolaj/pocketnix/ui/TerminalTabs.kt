package dev.nickolaj.pocketnix.ui

import android.view.View
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import dev.nickolaj.pocketnix.KnobRegistry
import dev.nickolaj.pocketnix.Vm
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.core.FeatureContent
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.ComposeContent
import dev.nickolaj.pocketnix.coreui.ExtraKeysBar
import dev.nickolaj.pocketnix.coreui.Modifiers
import dev.nickolaj.pocketnix.coreui.PagedMenu
import dev.nickolaj.pocketnix.coreui.TabSurface
import dev.nickolaj.pocketnix.coreui.extraKeyRows
import dev.nickolaj.pocketnix.terminal.Tab
import dev.nickolaj.pocketnix.terminal.TerminalFeature
import dev.nickolaj.pocketnix.terminal.TerminalScreen
import dev.nickolaj.pocketnix.terminal.TerminalUi

/**
 * The terminal's composables: one view per screen, showing the selected tab,
 * and what goes with it. [vm] is reached when drawn, after it's built.
 */
class TerminalTabs(private val terminal: TerminalFeature, private val ui: TerminalUi, private val vm: () -> Vm) : TerminalScreen {
    // The screen's controller, made with its first draw and gone with the activity.
    private var controller by mutableStateOf<TerminalController?>(null)
    private var modifierRevision by mutableIntStateOf(0)

    override val surface = TabSurface(key = "terminal", lasting = true, body = { shown -> Body(shown) }, footer = { Footer() })

    override val newTab: FeatureContent = ComposeContent { NewTabButton() }

    override fun palette(dismiss: () -> Unit): FeatureContent = ComposeContent {
        controller?.let { PaletteDialog(vm(), it, dismiss) }
    }

    override fun rename(tab: Tab, dismiss: () -> Unit): FeatureContent = ComposeContent {
        RenameDialog(tab.title, onDismiss = dismiss) { terminal.tabs.rename(tab.id, it) }
    }

    override fun shareTranscript(tab: Tab) = vm().terminalActions.shareTranscript(tab)

    @Composable
    private fun Body(shown: Boolean) {
        val vm = vm()
        val context = LocalContext.current
        // Where the context menu opens, in the view's pixels; null while it's closed.
        var menuAt by remember { mutableStateOf<IntOffset?>(null) }
        val c = remember {
            TerminalController(context, terminal.tabs, vm.settings, Modifiers()) { modifierRevision++ }.apply {
                onOpenLink = vm.terminalActions::open
                onContextMenu = { x, y -> menuAt = IntOffset(x.toInt(), y.toInt()) }
                controller = this
            }
        }
        DisposableEffect(c) {
            onDispose {
                c.release()
                if (controller === c) controller = null
                // Reopening the app starts with the keys, as a new screen does.
                ui.closeComposer()
            }
        }
        val tabs by terminal.tabs.tabs.collectAsState()
        val selected by terminal.tabs.selected.collectAsState()
        val typeface by terminal.typeface.collectAsState()
        val themeRevision by terminal.themeRevision.collectAsState()
        val keepScreenOn by vm.settings.flow(KnobRegistry.keepScreenOn).collectAsState()
        LaunchedEffect(selected, tabs, shown) { if (shown) c.show(terminal.tabs.current()) }
        LaunchedEffect(typeface) { c.setTypeface(typeface) }
        LaunchedEffect(themeRevision) { c.redraw() }
        LaunchedEffect(keepScreenOn) { c.view?.keepScreenOn = keepScreenOn }
        AndroidView(
            factory = { c.create().also { c.show(terminal.tabs.current()) } },
            // Hidden rather than removed: the controller keeps its one view.
            update = { it.visibility = if (shown) View.VISIBLE else View.INVISIBLE },
            modifier = Modifier.fillMaxSize()
        )
        // A zero-size anchor at the touch point: the menu drops from it.
        Box(Modifier.offset { menuAt ?: IntOffset.Zero }) {
            PagedMenu(
                expanded = menuAt != null,
                onDismiss = {
                    menuAt = null
                    c.clearStoredSelection()
                }
            ) { vm.terminalActions.menu(terminal.tabs.current(), c.storedSelection()) }
        }
    }

    @Composable
    private fun Footer() {
        val c = controller ?: return
        val config by vm().control.config.collectAsState()
        val composerOpen by ui.composerOpen.collectAsState()
        ExtraKeysBar(rows = extraKeyRows(config), modifiers = c.modifiers, revision = modifierRevision, onKey = c::press)
        if (composerOpen) Composer(c)
    }

    @Composable
    private fun NewTabButton() {
        val control = vm().control
        val config by control.config.collectAsState()
        val link by control.link.collectAsState()
        val profiles = config?.profiles?.map { it.name }.orEmpty()
        val canOpen = link is ControlChannel.Link.Up
        var menu by remember { mutableStateOf(false) }
        Box {
            Text(
                " + ",
                color = LocalContentColor.current.copy(alpha = if (canOpen) 1f else 0.3f),
                fontSize = 18.sp,
                modifier = Modifier
                    .combinedClickable(enabled = canOpen, onLongClick = { menu = profiles.size > 1 }, onClick = { terminal.openTab(null) })
                    .padding(horizontal = 8.dp, vertical = 2.dp)
            )
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                for (p in profiles) {
                    DropdownMenuItem(text = { Text(p) }, onClick = {
                        menu = false
                        terminal.openTab(p)
                    })
                }
            }
        }
    }
}

/** Asks for a tab's new title, starting from [current]; an empty one clears the user's. */
@Composable
private fun RenameDialog(current: String, onDismiss: () -> Unit, onRename: (String) -> Unit) {
    var title by remember { mutableStateOf(current) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Rename tab") },
        text = { OutlinedTextField(title, { title = it }, singleLine = true, modifier = Modifier.fillMaxWidth()) },
        confirmButton = {
            TextButton(onClick = {
                onDismiss()
                guard("renaming the tab") { onRename(title) }
            }) { Text("Rename") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
