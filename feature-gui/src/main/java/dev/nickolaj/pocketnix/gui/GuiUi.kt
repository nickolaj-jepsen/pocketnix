package dev.nickolaj.pocketnix.gui

import android.content.Context
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.core.FeatureDialog
import dev.nickolaj.pocketnix.core.MenuEntry
import dev.nickolaj.pocketnix.core.NoFeatureUi
import dev.nickolaj.pocketnix.core.OpenDialogs
import dev.nickolaj.pocketnix.core.WindowEntry
import dev.nickolaj.pocketnix.core.WindowFocusRequest
import dev.nickolaj.pocketnix.core.WindowFocusRequests
import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.WindowKind
import dev.nickolaj.pocketnix.core.WindowList
import dev.nickolaj.pocketnix.core.guestLifecycle
import dev.nickolaj.pocketnix.coreui.ComposeContent
import dev.nickolaj.pocketnix.coreui.ConfirmDialog
import dev.nickolaj.pocketnix.coreui.ExtraKeysBar
import dev.nickolaj.pocketnix.coreui.ShellPage
import dev.nickolaj.pocketnix.coreui.extraKeyRows
import dev.nickolaj.pocketnix.coreui.toEntry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

const val MENU_DESKTOP = "gui.desktop"
private const val DIALOG_CLOSE_DESKTOP = "gui.close-desktop"

/** The GUI's ⋮ entries. */
fun guiMenuEntries(desktop: Boolean, openDesktop: () -> Unit = {}): List<MenuEntry> = buildList {
    if (desktop) add(MenuEntry(MENU_DESKTOP, "Desktop", run = openDesktop))
}

/**
 * The GUI's part of the main screen: the windows as pages of the strip, which
 * end as their windows do, and with a backend that has no launcher of its own,
 * the entry that opens the desktop.
 */
class GuiUi(
    private val backends: GuiBackends,
    private val app: Context,
    private val control: ControlChannel,
    private val scope: CoroutineScope
) : NoFeatureUi() {
    private val catalog = backends.wayland.catalog
    private val open = OpenDialogs()
    private val focus = WindowFocusRequests()

    init {
        backends.requestFocus = { key, byGuest -> focus.request(key, byGuest) }
    }

    override val dialogs: StateFlow<List<FeatureDialog>> get() = open.list

    override val focusRequests: StateFlow<WindowFocusRequest?> = focus.flow

    override val menuEntries: StateFlow<List<MenuEntry>> = combine(control.config, backends.active) { cfg, active ->
        guiMenuEntries(desktop = active.launcher == null && cfg?.gui?.enable == true, openDesktop = active::open)
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    // One per window, so the strip doesn't take a new entry's page for another.
    private val pages = HashMap<WindowKey, ShellPage>()

    override val windows: StateFlow<WindowList> = combine(backends.wayland.windows, backends.video.stripWindows, backends.active) { _, _, _ -> windowList() }
        .stateIn(scope, SharingStarted.Eagerly, WindowList())

    /** Reads the state as it is, all at once: `complete` with a list from another moment would lose places in the strip. */
    private fun windowList(): WindowList {
        val active = backends.active.value
        val own = backends.wayland.windows.value
        // In a switch, one backend hears of the next guest before the other.
        val shown = (own.inApp + backends.video.stripWindows.value).filter { it.host == own.host }
        pages.keys.retainAll(shown.map { it.key }.toSet())
        return WindowList(
            host = own.host,
            kinds = setOf(WindowKind.WINDOW, WindowKind.DESKTOP),
            entries = shown.map(::windowEntry),
            away = own.ownTask.filter { it.host == own.host }.map { it.key.id }.toSet(),
            complete = own.complete && active === backends.wayland
        )
    }

    private fun windowEntry(w: GuiWindow): WindowEntry {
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
            close = { close(w.id, g) },
            setFullscreen = { on -> g.setFullscreen(w.id, on) }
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

    /** Closes window [id]. Its client decides, and may ask about unsaved work first; a desktop's clients won't hear of it, so this asks. */
    private fun close(id: Int, g: GuiBackend) {
        if (!g.closeEndsDesktop) return g.requestClose(id)
        open.show(DIALOG_CLOSE_DESKTOP) { dismiss ->
            ComposeContent {
                ConfirmDialog("End the desktop and every app in it?", onDismiss = dismiss) { g.requestClose(id) }
            }
        }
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
