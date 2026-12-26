package dev.nickolaj.pocketnix.gui

import android.content.Context
import android.widget.Toast
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.core.Banner
import dev.nickolaj.pocketnix.core.BannerTone
import dev.nickolaj.pocketnix.core.FeatureDialog
import dev.nickolaj.pocketnix.core.MenuEntry
import dev.nickolaj.pocketnix.core.NoFeatureUi
import dev.nickolaj.pocketnix.core.OpenDialogs
import dev.nickolaj.pocketnix.core.UiAction
import dev.nickolaj.pocketnix.core.WindowEntry
import dev.nickolaj.pocketnix.core.WindowFocusRequest
import dev.nickolaj.pocketnix.core.WindowFocusRequests
import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.WindowKind
import dev.nickolaj.pocketnix.core.WindowList
import dev.nickolaj.pocketnix.core.guestLifecycle
import dev.nickolaj.pocketnix.core.peerText
import dev.nickolaj.pocketnix.coreui.ComposeContent
import dev.nickolaj.pocketnix.coreui.ConfirmDialog
import dev.nickolaj.pocketnix.coreui.ShellPage
import dev.nickolaj.pocketnix.coreui.toEntry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

const val MENU_DESKTOP = "gui.desktop"
const val BANNER_MONITOR = "gui.monitor"
private const val DIALOG_CLOSE_DESKTOP = "gui.close-desktop"

/** The most of a window's title in a banner, in characters. */
private const val TITLE_MAX = 40

/** The GUI's ⋮ entries. */
fun guiMenuEntries(desktop: Boolean, openDesktop: () -> Unit = {}): List<MenuEntry> = buildList {
    if (desktop) add(MenuEntry(MENU_DESKTOP, "Desktop", run = openDesktop))
}

/** Whether window [front] can go to a monitor, where none of [windows] is yet. */
private fun canOffer(windows: List<WindowEntry>, front: WindowKey?): Boolean = windows.none { it.onMonitor } && windows.any { it.key == front && it.setOnMonitor != null }

/**
 * The GUI's part of the main screen: the windows as pages of the strip, which
 * end as their windows do, the offer of a monitor, and with a backend that has
 * no launcher of its own, the entry that opens the desktop.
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

    // One per window, so the strip doesn't take a new entry's page for another; and one per docking, so it does take a trackpad for one.
    private val pages = HashMap<WindowKey, Paged>()

    private class Paged(val docking: Int, val page: ShellPage)

    override val windows: StateFlow<WindowList> = combine(backends.wayland.windows, backends.video.stripWindows, backends.active, backends.wayland.monitor) { _, _, _, _ -> windowList() }
        .stateIn(scope, SharingStarted.Eagerly, WindowList())

    // By window, as each new banner would be drawn anew.
    override val banners: StateFlow<List<Banner>> = combine(windows, backends.front, backends.wayland.offersMonitor) { list, front, offers -> front.takeIf { offers && canOffer(list.entries, it) } }
        .distinctUntilChanged()
        .map { listOfNotNull(it?.let(::monitorBanner)) }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    // By its title, as in the overview no window is in front.
    private fun monitorBanner(front: WindowKey) = Banner(
        BANNER_MONITOR,
        "Show ${peerText(entry(front)?.title.orEmpty(), TITLE_MAX).ifEmpty { "this window" }} on the monitor?",
        listOf(
            UiAction("Show") { entry(front)?.setOnMonitor?.invoke(true) },
            UiAction("Not now") { backends.wayland.declineMonitor() }
        ),
        tone = BannerTone.ACCENT
    )

    private fun entry(key: WindowKey): WindowEntry? = windows.value.entries.firstOrNull { it.key == key }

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

    private fun pageOf(w: GuiWindow, g: GuiBackend): ShellPage {
        pages[w.key]?.takeIf { it.docking == w.docking }?.let { return it.page }
        val page = ShellPage { context, host -> GuiPage(g, g.pageView(context, host, w), control.config) }
        pages[w.key] = Paged(w.docking, page)
        return page
    }

    private fun windowEntry(w: GuiWindow): WindowEntry {
        val g = backends.of(w.kind)
        val docked = w.docking != 0
        return WindowEntry(
            key = w.key,
            // The desktop never comes back by itself, so nothing is to keep its place.
            saved = if (w.kind == WindowKind.DESKTOP) "" else w.key.id,
            app = w.app,
            title = w.title,
            origin = w.origin,
            page = pageOf(w, g),
            menu = { stripWindowMenu(g, w.id, newWindowOf(w.app)) { close(w.id, g) }.map { it.toEntry() } },
            close = { close(w.id, g) },
            setFullscreen = { on -> g.setFullscreen(w.id, on) },
            onMonitor = docked,
            setOnMonitor = if (docked || g.canShowOnMonitor) ({ on -> if (on) g.showOnMonitor(w.id) else g.showOnPhone(w.id) }) else null,
            fullscreen = w.fullscreen.takeIf { docked }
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
                ConfirmDialog("End the desktop and every app in it?", onDismiss = dismiss, confirmLabel = "End desktop", destructive = true) { g.requestClose(id) }
            }
        }
    }
}
