package dev.nickolaj.pocketnix.gui

import android.content.Context
import android.content.Intent
import android.widget.Toast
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
import dev.nickolaj.pocketnix.core.WindowEntry
import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.WindowKind
import dev.nickolaj.pocketnix.core.WindowList
import dev.nickolaj.pocketnix.core.guestLifecycle
import dev.nickolaj.pocketnix.coreui.ComposeContent
import dev.nickolaj.pocketnix.coreui.ConfirmDialog
import dev.nickolaj.pocketnix.coreui.ExtraKeysBar
import dev.nickolaj.pocketnix.coreui.MenuAction
import dev.nickolaj.pocketnix.coreui.ShellPage
import dev.nickolaj.pocketnix.coreui.TabSurface
import dev.nickolaj.pocketnix.coreui.extraKeyRows
import dev.nickolaj.pocketnix.coreui.toEntry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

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
 * The GUI's part of the main screen: the windows shown as tabs, or as pages
 * of the shell's strip, which end as their windows do, the launcher's entry,
 * and with a backend that has no launcher of its own, the entry that opens the
 * desktop.
 */
class GuiUi(
    private val backends: GuiBackends,
    private val app: Context,
    private val control: ControlChannel,
    private val scope: CoroutineScope,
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

    // One per window, so the strip doesn't take a new entry's page for another.
    private val pages = HashMap<WindowKey, ShellPage>()

    override val windows: StateFlow<WindowList> = combine(backends.wayland.windows, backends.video.tabWindows, backends.active) { _, _, _ -> windowList() }
        .stateIn(scope, SharingStarted.Eagerly, WindowList())

    /** Reads the state as it is, all at once: `complete` with a list from another moment would lose places in the strip. */
    private fun windowList(): WindowList {
        val active = backends.active.value
        val own = backends.wayland.windows.value
        // In a switch, one backend hears of the next guest before the other.
        val shown = (own.inApp + backends.video.tabWindows.value).filter { it.host == own.host }
        pages.keys.retainAll(shown.map { it.key }.toSet())
        return WindowList(
            host = own.host,
            kinds = setOf(WindowKind.WINDOW, WindowKind.DESKTOP),
            entries = shown.map(::windowEntry),
            away = own.ownTask.filter { it.host == own.host }.map { it.key.id }.toSet(),
            complete = own.complete && active === backends.wayland
        )
    }

    private fun windowEntry(w: WindowTab): WindowEntry {
        val g = backends.of(w.kind)
        return WindowEntry(
            key = w.key,
            // The desktop never comes back by itself, so nothing is to keep its place.
            saved = if (w.kind == WindowKind.DESKTOP) "" else w.key.id,
            app = w.app,
            title = w.title,
            origin = w.origin,
            page = pages.getOrPut(w.key) { ShellPage { context, host -> GuiPage(g, g.pageView(context, host, w)) { KeyRow(it) } } },
            menu = { stripWindowMenu(g, w.id, newWindowOf(w.app)) { close(w.id, g) }.map { it.toEntry() } },
            close = { close(w.id, g) }
        )
    }

    /** Opens another window of app-list entry [app]; null for one the list doesn't have. */
    internal fun newWindowOf(app: String): (() -> Unit)? = catalog.app(app)?.let { entry -> { newWindow(entry) } }

    private fun newWindow(entry: AppEntry) {
        val session = backends.wayland
        val launch = when (val o = session.openApp(entry.id, newWindow = true)) {
            is AppOpening.Launched -> o.launch
            is AppOpening.Missing -> return say(cantStart(app.guestLifecycle.status.value.boots, o.requirements.map { it.id }))
            is AppOpening.Raised -> return
        }
        scope.launch {
            val end = launch.state.first { it.ended }
            session.launches.forget(launch.id)
            if (end is LaunchState.Failed) say(launchFailed(entry.label, end))
        }
    }

    private fun say(s: SplashStatus) = Toast.makeText(app, s.text, Toast.LENGTH_LONG).show()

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
    private fun close(id: Int, g: GuiBackend = gui) {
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
        var surface by remember { mutableStateOf<WindowSurface?>(null) }
        DisposableEffect(id) {
            surface = gui.surfaceOf(id)
            onDispose { surface = null }
        }
        val density = LocalDensity.current
        val imeBottom = WindowInsets.ime.getBottom(density)
        // The fit measures a tab's window as if the keyboard weren't there.
        val keyboardHeight = (imeBottom - WindowInsets.systemBars.getBottom(density)).coerceAtLeast(0)
        SideEffect { surface?.keyboardHeight = keyboardHeight }
        LaunchedEffect(imeBottom > 0, surface) { if (imeBottom == 0) surface?.ime?.keyboardHidden() }
        surface?.let { KeyRow(it) }
    }

    /** The extra keys, typing into [surface] with its own keyboard. */
    @Composable
    private fun KeyRow(surface: WindowSurface) {
        val config by control.config.collectAsState()
        var revision by remember { mutableIntStateOf(0) }
        val ime = surface.ime
        DisposableEffect(ime) {
            ime.onModifiers = { revision++ }
            onDispose { ime.onModifiers = {} }
        }
        ExtraKeysBar(rows = extraKeyRows(config), modifiers = ime.modifiers, revision = revision, onKey = ime::extraKey, onKeyboard = ime::toggleKeyboard)
    }
}
