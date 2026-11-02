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
import dev.nickolaj.pocketnix.core.MenuEntry
import dev.nickolaj.pocketnix.core.NoFeatureUi
import dev.nickolaj.pocketnix.core.TabEntry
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

/** Window [id]'s entry in the tab strip. */
fun windowTabEntry(id: Int) = "gui.window:$id"

/**
 * Whether the ⋮ menu offers the launcher: for a guest with GUI on
 * ([guiEnabled]), apps listed from before ([listed]), or a [managed] guest,
 * whose launcher runs nixpkgs packages in a tab without a GUI.
 */
internal fun showsApps(guiEnabled: Boolean?, listed: Boolean, managed: Boolean): Boolean = guiEnabled == true || listed || managed

/** The GUI's ⋮ entries. */
fun guiMenuEntries(apps: Boolean, windowShown: Boolean, openApps: () -> Unit = {}, moveOut: () -> Unit = {}): List<MenuEntry> = buildList {
    if (apps) add(MenuEntry(MENU_APPS, "Apps", run = openApps))
    if (windowShown) add(MenuEntry(MENU_MOVE_OUT, MOVE_OUT, run = moveOut))
}

/**
 * The GUI's part of the main screen: the windows shown as tabs, which end as
 * their windows do, and the launcher's entry.
 */
class GuiUi(
    private val gui: GuiSession,
    private val app: Context,
    private val control: ControlChannel,
    scope: CoroutineScope,
    /** The window shown in place of the selected terminal, 0 for none. */
    shownWindow: StateFlow<Int>,
    private val selectWindow: (Int) -> Unit
) : NoFeatureUi() {
    override val menuEntries: StateFlow<List<MenuEntry>> = combine(control.config, gui.catalog.revision, shownWindow) { cfg, _, window ->
        guiMenuEntries(
            apps = showsApps(cfg?.gui?.enable, gui.catalog.apps.isNotEmpty(), cfg?.managedFlake != null),
            windowShown = window != 0,
            openApps = { app.startActivity(Intent(app, LauncherActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) },
            moveOut = { gui.move(window, "") }
        )
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    // One per window while it's in a tab, so its view isn't rebuilt with each new entry.
    private val surfaces = HashMap<Int, TabSurface>()

    override val tabEntries: StateFlow<List<TabEntry>> = combine(gui.tabWindows, shownWindow) { windows, shown ->
        surfaces.keys.retainAll(windows.map { it.id }.toSet())
        windows.map { entry(it, it.id == shown) }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    private fun entry(w: WindowTab, selected: Boolean) = TabEntry(
        id = windowTabEntry(w.id),
        title = w.title,
        content = surfaces.getOrPut(w.id) { surface(w.id) },
        menu = {
            windowMenu(
                gui,
                w.id,
                listOf(
                    MenuAction("Keyboard") { gui.surfaceOf(w.id)?.ime?.toggleKeyboard() },
                    MenuAction(MOVE_OUT) { gui.move(w.id, "") }
                )
            ).map { it.toEntry() }
        },
        mark = "▣ ",
        selected = selected,
        // The client decides: it may ask about unsaved work first.
        close = { gui.requestClose(w.id) },
        select = { selectWindow(w.id) }
    )

    private fun surface(id: Int) = TabSurface(
        key = windowTabEntry(id),
        lasting = false,
        body = { _ ->
            AndroidView(
                factory = { ctx -> gui.tabView(ctx, id) },
                onRelease = gui::release,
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
        ExtraKeysBar(rows = extraKeyRows(config), modifiers = ime.modifiers, revision = revision, onKey = ime::extraKey)
    }
}
