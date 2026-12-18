package dev.nickolaj.pocketnix.gui

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.systemBars
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.viewinterop.AndroidView
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.core.FeatureDialog
import dev.nickolaj.pocketnix.core.MenuEntry
import dev.nickolaj.pocketnix.core.NoFeatureUi
import dev.nickolaj.pocketnix.core.OpenDialogs
import dev.nickolaj.pocketnix.core.TabEntry
import dev.nickolaj.pocketnix.coreui.ComposeContent
import dev.nickolaj.pocketnix.coreui.ConfirmDialog
import dev.nickolaj.pocketnix.coreui.ExtraKeysBar
import dev.nickolaj.pocketnix.coreui.MenuAction
import dev.nickolaj.pocketnix.coreui.TabSurface
import dev.nickolaj.pocketnix.coreui.extraKeyRows
import dev.nickolaj.pocketnix.coreui.toEntry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

const val MENU_APPS = "gui.apps"
const val MENU_MOVE_OUT = "gui.move-out"
const val MENU_DESKTOP = "gui.desktop"
private const val DIALOG_CLOSE_DESKTOP = "gui.close-desktop"

/** Window [id]'s entry in the tab strip. */
fun windowTabEntry(id: Int) = "gui.window:$id"

/**
 * Whether the ⋮ menu offers the launcher: for a guest with GUI on
 * ([guiEnabled]), apps listed from before ([listed]), or a [managed] guest,
 * whose launcher runs nixpkgs packages in a tab without a GUI.
 */
fun showsApps(guiEnabled: Boolean?, listed: Boolean, managed: Boolean): Boolean = guiEnabled == true || listed || managed

/** The GUI's ⋮ entries. */
fun guiMenuEntries(apps: Boolean, windowShown: Boolean, desktop: Boolean = false, openApps: () -> Unit = {}, moveOut: () -> Unit = {}, openDesktop: () -> Unit = {}): List<MenuEntry> = buildList {
    if (desktop) add(MenuEntry(MENU_DESKTOP, "Desktop", run = openDesktop))
    if (apps) add(MenuEntry(MENU_APPS, "Apps", run = openApps))
    if (windowShown) add(MenuEntry(MENU_MOVE_OUT, MOVE_OUT, run = moveOut))
}

/**
 * The GUI's part of the main screen: the windows shown as tabs, which end as
 * their windows do, the launcher's entry, and with a backend that has no
 * launcher of its own, the entry that opens the desktop.
 */
class GuiUi(
    private val backends: GuiBackends,
    private val app: Context,
    private val control: ControlChannel,
    scope: CoroutineScope,
    /** The window shown in place of the selected terminal, 0 for none. */
    shownWindow: StateFlow<Int>,
    private val selectWindow: (Int) -> Unit
) : NoFeatureUi() {
    private val gui: GuiBackend get() = backends.active.value
    private val catalog = backends.wayland.catalog
    private val open = OpenDialogs()

    override val dialogs: StateFlow<List<FeatureDialog>> get() = open.list

    override val menuEntries: StateFlow<List<MenuEntry>> = combine(control.config, catalog.revision, shownWindow, backends.active) { cfg, _, window, active ->
        val listed = active.launcher != null && catalog.apps.isNotEmpty()
        val guiOn = cfg?.gui?.enable.takeIf { active.launcher != null }
        guiMenuEntries(
            apps = showsApps(guiOn, listed, cfg?.managedFlake != null),
            windowShown = window != 0 && active.canMoveOut,
            desktop = active.launcher == null && cfg?.gui?.enable == true,
            openApps = { app.startActivity(Intent(app, LauncherActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) },
            moveOut = { active.move(window, "") },
            openDesktop = active::open
        )
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    // One per window while it's in a tab, so its view isn't rebuilt with each new entry.
    private val surfaces = HashMap<Int, TabSurface>()

    override val tabEntries: StateFlow<List<TabEntry>> = combine(backends.tabWindows, shownWindow) { windows, shown ->
        surfaces.keys.retainAll(windows.map { it.id }.toSet())
        windows.map { entry(it, it.id == shown) }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    private fun entry(w: WindowTab, selected: Boolean) = TabEntry(
        id = windowTabEntry(w.id),
        title = w.title,
        content = surfaces.getOrPut(w.id) { surface(w.id) },
        menu = {
            val g = gui
            windowMenu(
                g,
                w.id,
                buildList {
                    add(MenuAction("Keyboard") { g.surfaceOf(w.id)?.ime?.toggleKeyboard() })
                    if (g.canMoveOut) add(MenuAction(MOVE_OUT) { g.move(w.id, "") })
                    if (g.canShowOnMonitor) add(MenuAction(SHOW_ON_MONITOR) { g.showOnMonitor(w.id) })
                },
                close = { close(w.id) }
            ).map { it.toEntry() }
        },
        mark = "▣ ",
        markDescription = "window",
        selected = selected,
        close = { close(w.id) },
        select = { selectWindow(w.id) }
    )

    /** Closes window [id]. Its client decides, and may ask about unsaved work first; a desktop's clients won't hear of it, so this asks. */
    private fun close(id: Int) {
        val g = gui
        if (!g.closeEndsDesktop) return g.requestClose(id)
        open.show(DIALOG_CLOSE_DESKTOP) { dismiss ->
            ComposeContent {
                ConfirmDialog("End the desktop and every app in it?", onDismiss = dismiss) { g.requestClose(id) }
            }
        }
    }

    private fun surface(id: Int) = TabSurface(
        key = windowTabEntry(id),
        lasting = false,
        body = { _ ->
            val g = remember { gui }
            AndroidView(
                factory = { ctx -> g.tabView(ctx, id) },
                onRelease = g::release,
                modifier = Modifier.fillMaxSize()
            )
        },
        footer = { Keys(id) }
    )

    /** The extra keys, typing into window [id] with its own keyboard, bound once its view is. */
    @Composable
    private fun Keys(id: Int) {
        val config by control.config.collectAsState()
        var revision by remember { mutableIntStateOf(0) }
        var surface by remember { mutableStateOf<WindowSurface?>(null) }
        DisposableEffect(id) {
            val s = gui.surfaceOf(id)
            s?.ime?.onModifiers = { revision++ }
            surface = s
            onDispose { surface = null }
        }
        val density = LocalDensity.current
        val imeBottom = WindowInsets.ime.getBottom(density)
        // The fit measures a tab's window as if the keyboard weren't there.
        val keyboardHeight = (imeBottom - WindowInsets.systemBars.getBottom(density)).coerceAtLeast(0)
        SideEffect { surface?.keyboardHeight = keyboardHeight }
        LaunchedEffect(imeBottom > 0, surface) { if (imeBottom == 0) surface?.ime?.keyboardHidden() }
        val ime = surface?.ime ?: return
        ExtraKeysBar(rows = extraKeyRows(config), modifiers = ime.modifiers, revision = revision, onKey = ime::extraKey, onKeyboard = ime::toggleKeyboard)
    }
}
