package dev.nickolaj.pocketnix.ui.shell

import android.annotation.SuppressLint
import android.graphics.Rect
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsAnimation
import android.view.WindowInsetsController
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import dev.nickolaj.pocketnix.core.KeysBeforeIme
import dev.nickolaj.pocketnix.core.Light
import dev.nickolaj.pocketnix.core.MenuEntry
import dev.nickolaj.pocketnix.core.Shell
import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.WindowKind
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.Draw
import dev.nickolaj.pocketnix.coreui.MenuAction
import dev.nickolaj.pocketnix.coreui.PageView
import dev.nickolaj.pocketnix.coreui.PocketnixTheme
import dev.nickolaj.pocketnix.coreui.RevealGesture
import dev.nickolaj.pocketnix.coreui.TouchExploration
import dev.nickolaj.pocketnix.shell.R
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.launch

/**
 * The main screen as one strip of pages with a bar under it, over [host]'s strip. The strip fills it, and the rest stands on
 * that: what the keyboard brings moves by translation, and the page in front is laid out anew once the keyboard is at rest.
 * The activity hands its lifecycle and keys on; everything is called on the main thread.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@SuppressLint("ViewConstructor")
class ShellRoot(private val activity: ComponentActivity, private val host: ShellHost) :
    FrameLayout(activity),
    Shell {
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, e -> Log.e(TAG, "the shell failed", e) }
    )
    private val store: StripStore get() = host.activeStrip.value
    private val back = ShellBack(activity, ::goBack)
    private val shortcuts = Shortcuts(
        strip = { store.strip.value },
        overview = { ui.overview },
        entries = { store.entries.value },
        refocus = { strip.refocus(rootView.findFocus()) },
        move = ::move
    )
    private val beforeIme = KeysBeforeIme()

    private var density = resources.displayMetrics.density
    private var reveal = RevealGesture(density)
    private var system = SystemInsets()
    private var edges = host.shellEdges.value

    /** The insets around a page with the bar, and around one with the whole screen. */
    private var normal = shellInsets(system, density, fullscreen = false, edges)
    private var full = shellInsets(system, density, fullscreen = true, edges)

    private var hidBars = false

    private val keyboard = KeyboardRoom()

    private var front: Front? = null
    private var started = false
    private var showing = false
    private var disposed = false

    // What the composables read.
    private var bar by mutableStateOf(BarState("", 0, 0))
    private var chrome by mutableStateOf(shellChrome(page = false, keys = false, fullscreen = false, overview = false, barStays = false, typing = false))
    private var page by mutableStateOf<PageView?>(null)

    /** Overlay and keyboard-restoration state, backed by pure transitions in [ShellUiState]. */
    private var ui by mutableStateOf(ShellUiState())
    private var gap by mutableIntStateOf(0)
    private var listPlace by mutableStateOf(ListPlace())

    /** What the list leaves free over the bar for [undo]. */
    private var listClears = 0
    private val bannerRoom = BannerRoom(::postDelayed, ::removeCallbacks) { strip.above = it }
    private val leftTyping = LeftTyping<Spot>()
    private val hosts = HostTrail()

    /** The host whose strip was shown last, and the one [front] is on. */
    private var shown: StripStore? = null
    private var frontOn: StripStore? = null

    /** The page that was used before the one in front. */
    private var lastUsed by mutableStateOf<Spot?>(null)

    /** The pane is made before it's first wanted, or a swipe up would drop frames over it. */
    private var paneMade by mutableStateOf(false)
    private var zoom = StripZoom()
    private var workspaces by mutableStateOf(host.workspaces.value.stacked())
    private var workspaceOffsetPx by mutableFloatStateOf(0f)
    private var overviewCardsTop by mutableIntStateOf(0)
    private var overviewCardsBottom by mutableIntStateOf(0)
    private var overviewAvailHeight by mutableIntStateOf(0)
    private var workspaceLeaning = 0

    private val touchExploration = TouchExploration(activity) {
        ui = ui.setTouchExploration(it)
        update()
    }

    private val callbacks = object : StripCallbacks {
        override fun held() = store.send(StripEvent.Held)

        override fun settled(at: Focus) = store.send(StripEvent.Settled(at))

        override fun landed(at: Focus) {
            hosts.landed(at)
            val again = leftTyping.landed(Spot(store.host, at), terminal = store.strip.value.keyAt(at)?.kind.let { it == WindowKind.TERMINAL || it == WindowKind.CONSOLE })
            // Before the page is asked for it: a landing can come ahead of what the store has yet to take.
            val opened = store.landed(at)
            // One that comes to the front because another closed in the list brings none: it would move the rows under the finger.
            val (next, restore) = ui.landed(opened || (again && !ui.list), page != null, page?.keepsKeyboard == true, keyboard.stays)
            ui = next
            if (restore) page?.showKeyboard()
        }

        override fun go(to: Focus) = pick(to)

        override fun close(key: WindowKey) = closeWindow(key)

        override fun overview(open: Boolean, to: Focus) = showOverview(open, to)

        override fun zoom(zoom: StripZoom) {
            this@ShellRoot.zoom = zoom
            overviewCardsBottom = (zoom.bottom - normal.padding.top).coerceAtLeast(0)
            showPane()
        }

        override fun threshold(past: Boolean) = feel(past)

        override fun fullscreen(key: WindowKey, on: Boolean) = store.send(StripEvent.Fullscreen(key, on))

        override fun front(front: Front) = frontIs(front)

        override fun keyboard(stays: Boolean) {
            // The overview's search isn't typing on a page.
            leftTyping.leaving(ui.typing(keyboard.stays) && (ui.typed || !ui.overview))
            if (!stays) hideKeyboard()
        }

        override fun workspaceDrag(dy: Float) {
            val list = workspaces
            val idx = list.indexOfFirst { it.focused }.coerceAtLeast(0)
            strip.stopWorkspaceAnimation()
            val offset = WorkspaceMotion.offset(dy, idx, list.size)
            workspaceOffsetPx = offset
            strip.workspaceOffsetPx = offset
            val nextLean = WorkspaceMotion.leaning(dy, idx, list.size, density, workspaceLeaning)
            if (nextLean != workspaceLeaning) {
                feel(nextLean != 0)
                workspaceLeaning = nextLean
            }
        }

        override fun workspaceRelease(dy: Float, vy: Float) {
            val list = workspaces
            val idx = list.indexOfFirst { it.focused }.coerceAtLeast(0)
            workspaceLeaning = 0
            val targetIdx = WorkspaceMotion.target(dy, vy, idx, list.size, density)
            if (targetIdx != idx && targetIdx in list.indices) {
                switchWorkspaceAnimated(list[targetIdx].id, forward = targetIdx > idx)
            } else {
                val from = workspaceOffsetPx
                workspaceOffsetPx = 0f
                strip.animateWorkspaceOffset(from)
            }
        }

        override fun workspaceCancel() {
            workspaceLeaning = 0
            val from = workspaceOffsetPx
            workspaceOffsetPx = 0f
            strip.animateWorkspaceOffset(from)
        }
    }

    private val barActions = object : BarActions {
        /** What this drag puts away when it ends as a swipe down. */
        private var away = BackOrder.Step.DONE

        // The keyboard goes before the overview, which stays as it is then.
        private val zooms get() = !ui.overview || away == BackOrder.Step.CLOSE_OVERVIEW

        override fun grab() {
            // The list, which stands over all of that, is gone by now.
            away = if (ui.list) BackOrder.Step.DONE else BackOrder.swipeDown(ui.overview, ui.revealed, keyboard.target > 0)
            showList(false)
            strip.grab(BarGesture.WAY_DOWN_DP * density)
        }

        override fun drag(dx: Float, up: Float, down: Boolean) {
            strip.drag(dx, if (zooms) up else 0f)
            val now = down && away == BackOrder.Step.HIDE_KEYBOARD
            if (now == ui.hides) return
            ui = ui.setHides(now)
            feel(now)
        }

        override fun release(vx: Float, up: Float, down: Boolean) {
            ui = ui.setHides(false)
            strip.release(vx, if (zooms) up else 0f)
            // The strip has closed the overview itself, or left it open.
            if (down && away != BackOrder.Step.CLOSE_OVERVIEW) take(away)
        }

        override fun cancel() {
            ui = ui.setHides(false)
            strip.cancel()
        }

        override fun go(page: Int) {
            val s = store.strip.value
            s.stops.getOrNull(page)?.let(s::target)?.let(::goTo)
        }

        override fun step(by: Int) = goTo(Target.Step(by))

        override fun lastUsed() {
            val to = pageUsedBefore()
            if (to == null || to == ownLastUsed()) goTo(Target.LastUsed) else goTo(to)
            showOverview(false)
        }

        override fun overview() = if (ui.overview && pageUsedBefore() != null) lastUsed() else showOverview(!ui.overview)

        override fun list() = if (ui.list && pageUsedBefore() != null) lastUsed() else showList(!ui.list)

        override fun keyboard() {
            showList(false)
            val p = page.takeIf { !ui.overview }
            if (p != null) p.toggleKeyboard() else hideKeyboard()
        }

        override fun hideKeyboard() = this@ShellRoot.hideKeyboard()

        override fun leaveFullscreen() = take(BackOrder.Step.LEAVE_FULLSCREEN)

        // A grant or a pushed disk tells nobody.
        override fun menu(open: Boolean) {
            if (open) {
                showList(false)
                host.menuOpens()
            }
            ui = ui.setMenu(open)
        }
    }

    private val listActions = object : PageListActions {
        override fun pick(at: Focus) = this@ShellRoot.pick(at)

        override fun close(key: WindowKey) = closeWindow(key)

        override fun newTerminal() = move(ShellMove.NewTerminal)

        override fun startEnded() = host.startEndedTerminals()

        override fun closeEnded() = host.closeEndedTerminals()

        override fun switchWorkspace(id: String) {
            host.switchWorkspace(id, connect = !ui.overview)
        }

        override fun openHosts() {
            showList(false)
            host.openHosts()
        }

        override fun dismiss() = showList(false)
    }

    private var strip = newStrip()
    private val workspacesView = composed(R.id.shell_workspaces) {
        if (ui.overview && !ui.searching && workspaces.size > 1) {
            WorkspaceOverview(
                workspaces = workspaces,
                cardsTopPx = overviewCardsTop,
                cardsBottomPx = overviewCardsBottom,
                availHeightPx = overviewAvailHeight,
                offsetPx = workspaceOffsetPx,
                opacity = if (ui.leansOut) 1f else PANE_FAINT,
                onSelect = { id ->
                    val list = workspaces
                    val cur = list.indexOfFirst { it.focused }
                    val target = list.indexOfFirst { it.id == id }
                    if (target >= 0 && target != cur) switchWorkspaceAnimated(id, forward = target > cur)
                },
                onOpenHosts = { host.openHosts() },
                onDrag = { dy -> guard("shell: dragging the hosts") { callbacks.workspaceDrag(dy) } },
                onRelease = { dy, vy -> guard("shell: letting go of the hosts") { callbacks.workspaceRelease(dy, vy) } },
                modifier = Modifier.fillMaxSize()
            )
        }
    }
    private val paneContent = composed(R.id.shell_pane) {
        val close = { guard("shell: closing the overview") { closeOverview() } }
        // Over the pages while it's searched: the keyboard leaves no room under them.
        val behind = if (ui.searching) MaterialTheme.colorScheme.surfaceContainer else Color.Transparent
        // Takes the touches, which would go to the pages it covers.
        val touches = if (ui.searching) Modifier.pointerInput(Unit) {} else Modifier
        if (paneMade) Box(Modifier.fillMaxSize().background(behind).then(touches), Alignment.BottomCenter) { host.OverviewPaneContent(ui.overview, close, Modifier.fillMaxWidth()) }
    }
    private val pane = Pane()
    private val barView = composed(R.id.shell_bar) { Bar() }
    private val footer = composed(R.id.shell_footer) {
        val p = page
        if (p != null && chrome.keys) {
            key(p) {
                Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer)) { p.footer() }
            }
        }
    }

    // Separate ComposeViews: listView hides pane/footer/banners from TalkBack, and barView/footer translate independently with the IME.
    private val banners = composed(R.id.shell_banners) { host.BannerOverlayContent(Modifier.fillMaxWidth()) }
    private val listView = composed(R.id.shell_list) { if (ui.list) PageList(host, listPlace, lastUsed, listActions) }
    private val undo = composed(R.id.shell_undo) {
        val offer by host.undo.collectAsState()
        UndoBar(offer)
    }
    private val dialogs = composed(R.id.shell_dialogs) { Dialogs() }

    init {
        addView(strip, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(pane, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        // Over the pane, so that the other hosts take touches; the empty room falls through.
        addView(workspacesView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        workspacesView.visibility = GONE
        addView(barView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        // Over the bar's gap, which it may cover.
        addView(footer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        addView(banners, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP))
        // Over the bar too, which it leaves free where it can.
        addView(listView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        listView.visibility = GONE
        // Over the list, where a page can close too.
        addView(undo, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        // Dialogs have windows of their own.
        addView(dialogs, LayoutParams(0, 0))
        pane.addView(paneContent)
        // Not gone: it's laid out by the time a swipe shows it.
        pane.visibility = INVISIBLE
        footer.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            // Not now: it lays the page in front out again, and this is a layout.
            if (bottom - top != oldBottom - oldTop) post { guard("shell: the footer's height") { update() } }
        }
        banners.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) post { guard("shell: the banners' height") { clearBanners() } }
        }
        undo.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (ui.list && bottom - top != oldBottom - oldTop) post { guard("shell: the undo's height") { lift() } }
        }
        setWindowInsetsAnimationCallback(KeyboardMotion())
        controller?.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    private fun composed(id: Int, content: @Composable () -> Unit) = ComposeView(activity).apply {
        this.id = id
        setContent {
            PocketnixTheme { CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface, content = content) }
        }
    }

    private fun newStrip(): StripView {
        val launcher = composed(R.id.shell_launcher) { Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) { host.LauncherContent(Modifier.fillMaxSize()) } }
        return StripView(activity, launcher, ShellColors.of(activity), callbacks, host.icons, density).apply {
            onWorkspaceOffset = { workspaceOffsetPx = it }
        }
    }

    @Composable
    private fun Bar() {
        // Over a page it has nothing behind it that it could be a part of.
        val shape = RoundedCornerShape(if (ui.revealed && !chrome.keys) FLOATING_CORNER_DP.dp else 0.dp).copy(bottomStart = SQUARE, bottomEnd = SQUARE)
        Column(Modifier.clip(shape).background(MaterialTheme.colorScheme.surfaceContainer)) {
            ShellBar(
                bar,
                barActions,
                ::menu,
                menuOpen = ui.menu,
                lit = ui.leansOut,
                keyboard = chrome.keyboard,
                hides = ui.hides,
                exit = chrome.exit,
                keys = page?.keys.takeIf { chrome.keys },
                ready = ::risen
            )
            // Takes the touches, which would go to the page under it.
            Spacer(Modifier.fillMaxWidth().height(with(LocalDensity.current) { gap.toDp() }).pointerInput(Unit) {})
        }
    }

    @Composable
    private fun Dialogs() {
        val list by host.dialogs.collectAsState()
        // A dialog lasts as long as the screen it opened on.
        DisposableEffect(host) { onDispose { guard("shell: dismissing the dialogs") { host.dialogs.value.forEach { it.dismiss() } } } }
        for (d in list) key(d.id) { d.content.Draw() }
    }

    private fun menu(): List<MenuAction> {
        val window = store.strip.value.inFront(ui.overview)?.let { store.entries.value[it] }
        val own = window?.let { w -> guard("building the menu of ${w.title}", emptyList()) { w.menu() } }
        val swipes = listOf(MenuEntry("shell.keyboard", HIDE_KEYBOARD) { hideKeyboard() }, MenuEntry("shell.overview", "Overview") { showOverview(true) })
        val its = hostEntry(host.guestName.value, host.guestStatus.value, host::openHost).takeIf { !host.noHost }
        return shellMenu(own.orEmpty(), host.menuEntries.value, its, swipes.takeIf { chrome.keys }.orEmpty())
    }

    // --- The strip ---

    /** Follows the strip from now on. Once: it starts with the first insets, or the pages would be laid out twice. */
    private fun begin() {
        if (showing || disposed) return
        showing = true
        fun <T> follow(flow: Flow<T>, take: (T) -> Unit) = scope.launch { flow.collect { guard("shell") { take(it) } } }
        follow(host.activeStrip.flatMapLatest { it.strip }) { show() }
        follow(host.activeStrip.flatMapLatest { it.entries }) { show() }
        follow(host.workspaces) { list ->
            val hadMulti = workspaces.size > 1
            workspaces = list.stacked()
            val multi = workspaces.size > 1
            strip.verticalWorkspaces = multi
            if (hadMulti != multi) update() else updateWorkspacesOverlay()
            updateBar()
        }
        // The person asked for a page by other means than the strip's, as in a dialog: to see it, not its card.
        follow(host.activeStrip.flatMapLatest { it.userFocusSeq.drop(1) }) {
            // Later: the page may take a moment to reach the strip.
            post { guard("shell: closing the overview") { if (ui.overview) closeOverview() } }
        }
        follow(host.shellEdges) {
            edges = it
            update()
        }
        Looper.myQueue().addIdleHandler {
            paneMade = true
            false
        }
    }

    private fun show() {
        hostChanged()
        strip.show(store.strip.value, store.entries.value)
        // After: the pages of the host before keep the room they had.
        clearBanners()
        // Showing it can have changed it.
        updateBar()
    }

    private fun clearBanners() {
        if (disposed) return
        bannerRoom.host = store.host
        // Over the launcher there are none, whatever stands over the other pages: it has them among its own content.
        if (store.strip.value.focus != Focus.Launcher) bannerRoom.stand(banners.height)
    }

    /** Notes when the strip is another host's than before, whoever switched. */
    private fun hostChanged() {
        val now = store
        val before = shown
        if (now === before) return
        shown = now
        if (before == null) return
        if (ui.overview) {
            before.send(StripEvent.Browse(false))
            now.send(StripEvent.Browse(true))
        } else {
            hosts.left(Spot(before.host, before.strip.value.focus))
        }
    }

    private fun stripOf(id: String): StripStore? = store.takeIf { it.host == id } ?: host.stripOf(id)

    private fun ownLastUsed(): Spot? = store.strip.value.lastUsed?.let { Spot(store.host, it) }

    /** The page that was used before the one in front, or the one the overview was opened on, on any host that is connected. */
    private fun pageUsedBefore(): Spot? {
        hosts.lastUsed()?.takeIf { used -> workspaces.any { it.id == used.host && it.connected } }?.let { return it }
        val from = hosts.origin ?: return ownLastUsed()
        return stripOf(from.host)?.strip?.value?.lastUsed(from.at)?.let { Spot(from.host, it) }
    }

    /** The name of [page], after its host's where that isn't the one in front. */
    private fun titleOf(page: Spot): String {
        val title = if (page.at == Focus.Launcher) PageHolder.LAUNCHER_TITLE else stripOf(page.host)?.let { pageTitle(it.entries.value[it.strip.value.keyAt(page.at)]) }.orEmpty()
        return workspaces.firstOrNull { it.id == page.host && !it.focused }?.let { "${it.name}: $title" } ?: title
    }

    private fun updateBar() {
        lastUsed = pageUsedBefore()
        val multi = workspaces.size > 1
        val current = workspaces.firstOrNull { it.focused }
        bar = barState(
            store.strip.value,
            store.entries.value,
            ui.overview,
            ui.list,
            lastUsed = lastUsed?.let(::titleOf),
            host = if (multi) current?.name ?: host.guestName.value else null,
            light = current?.status?.light ?: Light.OFF
        )
    }

    private fun switchWorkspaceAnimated(id: String, forward: Boolean) {
        if (!host.switchWorkspace(id, connect = !ui.overview)) {
            workspaceOffsetPx = 0f
            strip.animateWorkspaceOffset(0f)
            return
        }
        val slide = WORKSPACE_SLIDE_DP * density * if (forward) 1f else -1f
        workspaceOffsetPx = 0f
        strip.animateWorkspaceOffset(slide)
    }

    private fun updateWorkspacesOverlay() {
        workspacesView.visibility = if (ui.overview && !ui.searching && workspaces.size > 1) VISIBLE else GONE
    }

    private fun goTo(to: Target) {
        showList(false)
        store.send(StripEvent.Go(to, By.USER))
    }

    /** Goes to [to], whose strip is sent there first: it comes in on that page. Connects nothing. False when the host can't be switched now. */
    private fun goTo(to: Spot): Boolean {
        showList(false)
        val there = stripOf(to.host) ?: return false
        there.strip.value.target(to.at)?.let { there.send(StripEvent.Go(it, By.USER)) }
        return there === store || host.switchWorkspace(to.host, connect = false)
    }

    /** Goes to page [to], out of the overview too. */
    private fun pick(to: Focus) {
        store.strip.value.target(to)?.let(::goTo)
        showOverview(false)
    }

    private fun showList(open: Boolean) {
        if (ui.list == open) return
        // The toolbar and the handles are in windows of their own, which would stay over the list.
        if (open) page?.endSelection()
        ui = ui.setList(open)
        listClears = 0
        listView.visibility = if (open) VISIBLE else GONE
        // A screen reader is to stay in the list and on the bar. The strip itself is no thing to it either way.
        val behind = if (open) IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else IMPORTANT_FOR_ACCESSIBILITY_AUTO
        for (v in listOf(workspacesView, pane, footer, banners)) v.importantForAccessibility = behind
        strip.importantForAccessibility = if (open) behind else IMPORTANT_FOR_ACCESSIBILITY_NO
        updateBar()
        lift()
    }

    private fun closeWindow(key: WindowKey) = guard("shell: closing a window") { store.entries.value[key]?.close?.invoke() }

    private fun frontIs(f: Front) {
        ui = ui.frontChanged(f.at == front?.at && frontOn === store, f.fullscreen)
        front = f
        frontOn = store
        page = f.page
        update()
    }

    /** Tells the finger that letting go now does something else, or no longer does. Android leaves it out where the person has haptics off. */
    private fun feel(past: Boolean) {
        performHapticFeedback(if (past) HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE else HapticFeedbackConstants.GESTURE_THRESHOLD_DEACTIVATE)
    }

    /** Closed, the strip goes [to] a page. The list of the pages goes either way. */
    private fun showOverview(open: Boolean, to: Focus = store.strip.value.focus) {
        showList(false)
        if (ui.overview == open) return
        ui = ui.setOverview(open, to, front?.at, front?.fullscreen == true, keyboard.stays)
        // Before the strip lands. Whoever closes it on another host stays there.
        if (open) {
            hosts.opened(Spot(store.host, store.strip.value.focus))
        } else if (hosts.closed(store.host)) {
            host.connect(store.host)
        }
        store.send(StripEvent.Browse(open))
        // Before the strip flies back: with animations off that lands at once, and may bring the keyboard in again.
        if (!open) hideKeyboard()
        strip.overview = open
        if (!open) {
            workspaceLeaning = 0
            workspaceOffsetPx = 0f
            strip.stopWorkspaceAnimation()
            strip.workspaceOffsetPx = 0f
        }
        if (open) hideKeyboard()
        updateBar()
        update()
    }

    private inner class Pane : FrameLayout(activity) {
        private var taking = false

        // Before the overview is open and once it closes, the touches are the strip's.
        override fun dispatchTouchEvent(e: MotionEvent): Boolean {
            if (e.actionMasked == MotionEvent.ACTION_DOWN) {
                taking = ui.overview
                // What's tapped here is for the page that a flick has just brought to the middle.
                if (taking) guard("shell: a touch under the pages") { strip.arrive() }
            }
            return taking && super.dispatchTouchEvent(e)
        }
    }

    /** Draws the pane as the strip's zoom has it. It changes nothing about the layout, as it can come in one. */
    private fun showPane() {
        val look = paneLook(ui.overview, ui.searching, zoom, pane.top)
        ui = ui.zoomUpdated(zoom.out)
        val shown = look.shown && !ui.searchLeft
        if (shown) paneMade = true
        if (shown != pane.isVisible) {
            pane.animate().cancel()
            pane.alpha = if (ui.leansOut) 1f else PANE_FAINT
            pane.isInvisible = !shown
        }
        pane.clipBounds = if (look.hidden > 0) Rect(0, look.hidden, pane.width, pane.height.coerceAtLeast(look.hidden)) else null
        if (look.strong != ui.leansOut) {
            ui = ui.setLeansOut(look.strong)
            pane.animate().alpha(if (ui.leansOut) 1f else PANE_FAINT).setDuration(PANE_FADE_MS)
        }
    }

    /** Goes to guest window [key], now or once it's there. */
    fun goTo(key: WindowKey) {
        goTo(Target.Window(key))
        closeOverview()
    }

    /** Closes it to where the tabs' last pick goes. */
    fun closeOverview() {
        // First, or the page before that would have the focus back for a moment.
        store.catchUp()
        showOverview(false)
    }

    /** A notification brought the app forward, once the page it names has the focus: Back is to leave the app again. */
    fun cameForward() {
        store.send(StripEvent.Anew)
        hosts.anew()
    }

    // --- Insets and the keyboard ---

    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        guard("shell: insets") { read(insets) }
        guard("shell: beginning") { begin() }
        // The pages and the bar have their room from here.
        return WindowInsets.CONSUMED
    }

    private fun read(i: WindowInsets) {
        fun sides(types: Int) = i.getInsetsIgnoringVisibility(types).let { Sides(it.left, it.top, it.right, it.bottom) }
        system = SystemInsets(
            statusBars = sides(TOP_BARS),
            navigationBars = sides(WindowInsets.Type.navigationBars()),
            systemGestures = sides(WindowInsets.Type.systemGestures()),
            mandatoryGestures = sides(WindowInsets.Type.mandatorySystemGestures()),
            cutout = sides(WindowInsets.Type.displayCutout())
        )
        val before = keyboard.target
        keyboard.insets(i.keyboard)
        ui = ui.insetsChanged(before, keyboard.target)
        update()
        if (before > 0 && keyboard.target == 0) page?.keyboardHidden()
    }

    private val controller get() = activity.window.decorView.windowInsetsController

    private val WindowInsets.keyboard: Int get() = getInsets(WindowInsets.Type.ime()).bottom

    private inner class KeyboardMotion : WindowInsetsAnimation.Callback(DISPATCH_MODE_STOP) {
        override fun onPrepare(animation: WindowInsetsAnimation) {
            if (animation.typeMask and WindowInsets.Type.ime() != 0) keyboard.begins(animation)
        }

        override fun onProgress(insets: WindowInsets, running: List<WindowInsetsAnimation>): WindowInsets {
            guard("shell: the keyboard moves") { if (keyboard.moves(insets.keyboard)) lift() }
            return insets
        }

        override fun onEnd(animation: WindowInsetsAnimation) = guard("shell: the keyboard rests") {
            if (keyboard.ends(animation)) update()
        }
    }

    private fun hideKeyboard() {
        if (keyboard.target == 0 && !ui.returning) return
        ui = ui.hideKeyboardRequested()
        page?.keyboardDismissed()
        controller?.hide(WindowInsets.Type.ime())
        if (keyboard.target == 0) return
        // After: it ends an animation that brings the keyboard in.
        keyboard.hidden()
        update()
    }

    /** Brings everything on the screen in line with the state here. */
    private fun update() {
        if (disposed) return
        val fullscreen = front?.fullscreen == true
        chrome = shellChrome(page != null, keys = page?.keys != null, fullscreen, ui.overview, barStays = ui.barStays, typing = keyboard.typing)
        normal = shellInsets(system, density, fullscreen = false, edges)
        full = shellInsets(system, density, fullscreen = true, edges)
        val now = if (fullscreen) full else normal
        gap = normal.padding.bottom
        systemBars(now)
        strip.edges = now.edges
        val bottom = normal.padding.bottom + barHeight
        strip.room(normal.padding.copy(bottom = bottom), if (ui.exploring) full.padding.copy(bottom = bottom) else full.padding)

        val placed = listOf(
            workspacesView.margins(normal.padding.left, normal.padding.top, normal.padding.right, normal.padding.bottom + barHeight),
            barView.margins(normal.padding.left, 0, normal.padding.right, 0),
            footer.margins(normal.padding.left, 0, normal.padding.right, 0),
            banners.margins(now.padding.left, now.padding.top, now.padding.right, 0),
            undo.margins(normal.padding.left, 0, normal.padding.right, bottom),
            arrangeOverview(height)
        )
        if (true in placed) requestLayout()
        barView.visibility = if (chrome.bar) VISIBLE else GONE
        if (!chrome.bar) showList(false)
        ui = ui.chromeUpdated(chrome.bar)
        updateWorkspacesOverlay()
        showPane()
        lift()
        // A page is laid out for where the keyboard ends up, and not on its way.
        val over = footerHeight + if (fullscreen && !ui.exploring && chrome.keys) barHeight else 0
        keyboard.taken?.let { strip.covered = if (ui.overview || it == 0) 0 else coveredHeight(it, over, freeUnder(fullscreen, ui.exploring, normal.padding, full.padding)) }
    }

    private val barHeight: Int get() = (BAR_HEIGHT_DP * density).roundToInt()

    private val footerHeight: Int get() = if (chrome.keys) footer.height else 0

    /**
     * The bar is clear of its place at rest, where a second tap on the keyboard's button would be one on a key, or as high as
     * it gets: a hardware keyboard leaves Android's a low strip.
     */
    private fun risen() = -barView.translationY >= barHeight || (keyboard.now > 0 && keyboard.now >= keyboard.open)

    private fun lift() {
        val up = lift(keyboard.now, keyboard.open, footerHeight, normal.padding.bottom, below = if (chrome.passing) barHeight + normal.padding.bottom else 0)
        barView.translationY = -up.bar.toFloat()
        footer.translationY = -up.footer.toFloat()
        // Not with a bar that leaves the screen.
        undo.translationY = -up.bar.coerceAtLeast(0).toFloat()
        if (!ui.list) return
        // Not less again: the rows would move under a finger once the offer is over.
        listClears = maxOf(listClears, undo.height)
        listPlace = listPlace(height, normal.padding, normal.padding.bottom + barHeight + up.bar, keyboard.now, density, listClears)
    }

    /** Whether they're others than before, and so the shell is to be laid out: this doesn't ask for it, as it may be in one. */
    private fun View.margins(left: Int, top: Int, right: Int, bottom: Int): Boolean {
        val p = layoutParams as LayoutParams
        if (p.leftMargin == left && p.topMargin == top && p.rightMargin == right && p.bottomMargin == bottom) return false
        p.setMargins(left, top, right, bottom)
        return true
    }

    /** Divides a shell [height] pixels high between the zoomed pages and what's under them; whether that's [margins] news. */
    private fun arrangeOverview(height: Int): Boolean {
        val pad = normal.padding
        val avail = (height - pad.top - pad.bottom - barHeight).coerceAtLeast(0)
        val plan = overviewPlan(avail, density, multiHost = workspaces.size > 1)
        overviewAvailHeight = avail
        overviewCardsTop = plan.cards
        if (overviewCardsBottom == 0) overviewCardsBottom = plan.pane
        strip.overviewTop = plan.cards
        return if (ui.searching) {
            pane.margins(pad.left, pad.top, pad.right, maxOf(pad.bottom, keyboard.target) + barHeight)
        } else {
            pane.margins(pad.left, pad.top + plan.pane, pad.right, pad.bottom + barHeight)
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        guard("shell: measure") { arrangeOverview(MeasureSpec.getSize(heightMeasureSpec)) }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (changed && ui.list) guard("shell: the list's place") { lift() }
        // The pane may stand elsewhere, and the strip was laid out before it.
        guard("shell: layout") { showPane() }
    }

    private fun systemBars(i: ShellInsets) {
        val controller = controller ?: return
        if (i.hideBars == hidBars) return
        hidBars = i.hideBars
        if (hidBars) controller.hide(BARS) else controller.show(BARS)
    }

    // --- Touch, keys and Back ---

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean = guard("shell: touch", false) {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> touchBegan(ev)

            MotionEvent.ACTION_MOVE -> if (reveal.move(ev.x, ev.y)) {
                ui = ui.setRevealed(true)
                update()
                return@guard true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                reveal.stop()
                // Wherever it came down: the pages and the pane would take it for a touch of their own.
                if (strip.dragging) {
                    strip.settle()
                    return@guard true
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> reveal.stop()
        }
        false
    }

    private fun touchBegan(e: MotionEvent) {
        hosts.acted()
        reveal.stop()
        // The touch is the list's, or the bar's.
        if (ui.list) return
        // A bar that's there with a low keyboard has the swipes that begin on it.
        if (front?.fullscreen != true || ui.overview || ui.exploring || chrome.passing) return
        if (!ui.revealed) {
            val finger = !e.isFromSource(InputDevice.SOURCE_MOUSE) && e.getToolType(0) != MotionEvent.TOOL_TYPE_MOUSE
            reveal.down(e.x, e.y, height.toFloat(), system.mandatoryGestures.bottom, finger)
        } else if (e.y < barView.y) {
            // The person is back at the page.
            ui = ui.setRevealed(false)
            update()
        }
    }

    // A page that scrolls mustn't keep the bar from coming. And Compose asks for the whole of a drag on the bar, which would
    // hide a second finger from here.
    override fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
        if (!disallowIntercept || !(reveal.waiting || strip.dragging)) super.requestDisallowInterceptTouchEvent(disallowIntercept)
    }

    // Only the page's: of another view's keys, Android has a use for those that nothing here takes.
    override fun dispatchKeyEventPreIme(event: KeyEvent): Boolean {
        val takes = guard("shell: key before the input method", false) { beforeIme.takes(event, may = page?.view?.hasFocus() == true) }
        if (!takes) return super.dispatchKeyEventPreIme(event)
        // From the top, the way of the keys that come out of the input method.
        rootView.dispatchKeyEvent(event)
        return true
    }

    /** A key of the shell's own Android window, before any view gets it; whether it's the shell's. */
    fun key(e: KeyEvent): Boolean = key(e, null, ::dispatchKeyEvent)

    override fun key(e: KeyEvent, window: WindowKey?, release: (KeyEvent) -> Unit): Boolean {
        if (e.action == KeyEvent.ACTION_DOWN) hosts.acted()
        return shortcuts.key(e.action, e.keyCode, e.scanCode, e.repeatCount > 0, e.metaState, window) { release(it.of(e)) }
    }

    private fun move(m: ShellMove) {
        when (m) {
            is ShellMove.Go -> if (m.to == Target.LastUsed) barActions.lastUsed() else goTo(m.to)

            is ShellMove.Overview -> showOverview(m.open)

            ShellMove.NewTerminal -> if (host.newTerminal()) closeOverview()

            is ShellMove.Close -> closeWindow(m.key)

            is ShellMove.Fullscreen -> store.entries.value[m.key]?.setFullscreen?.invoke(m.on)

            is ShellMove.Monitor -> store.entries.value[m.key]?.setOnMonitor?.invoke(m.on)

            is ShellMove.WorkspaceStep -> {
                val list = workspaces
                if (list.size > 1) {
                    val cur = list.indexOfFirst { it.focused }.coerceAtLeast(0)
                    val target = (cur + m.delta).coerceIn(0, list.lastIndex)
                    if (target != cur) {
                        if (ui.overview) switchWorkspaceAnimated(list[target].id, forward = target > cur) else host.switchWorkspace(list[target].id)
                    }
                }
            }

            ShellMove.Hosts -> if (workspaces.size > 1) showList(!ui.list) else host.openHosts()
        }
    }

    private fun goBack() {
        strip.arrive()
        val s = store.strip.value
        // On the way to another page, the one with the whole screen is behind the person.
        val fullscreen = front?.let { it.fullscreen && it.at == strip.heading } == true
        val closes = keyboard.target > 0 && !system.backGesture
        take(BackOrder.step(s.before != null || backToHost() != null, ui.list, ui.overview, fullscreen, closes) { page?.endSelection() == true })
    }

    /** The page on another host that Back returns to; null when it's this strip's to say. */
    private fun backToHost(): Spot? = store.strip.value.let { hosts.back(it.focus, it.before) }?.takeIf { to -> host.workspaces.value.any { it.id == to.host } }

    /** Out of the overview to the page it was opened on, wherever the person has looked since. */
    private fun leaveOverview() {
        val from = hosts.origin
        val s = store.strip.value
        if (from != null && from.host != store.host) {
            goTo(from)
            showOverview(false)
        } else {
            (from?.at ?: s.from)?.takeIf { it != s.focus && it in s.stops }?.let(::pick) ?: showOverview(false)
        }
    }

    private fun take(step: BackOrder.Step) {
        when (step) {
            BackOrder.Step.DONE -> {}

            BackOrder.Step.CLOSE_LIST -> showList(false)

            BackOrder.Step.HIDE_KEYBOARD -> hideKeyboard()

            BackOrder.Step.CLOSE_OVERVIEW -> leaveOverview()

            BackOrder.Step.HIDE_BAR -> {
                ui = ui.setRevealed(false)
                update()
            }

            BackOrder.Step.LEAVE_FULLSCREEN -> front?.at?.let(store.strip.value::keyAt)?.let {
                store.entries.value[it]?.setFullscreen?.invoke(false)
                // A page without a view passes nothing on.
                store.send(StripEvent.Fullscreen(it, false))
            }

            BackOrder.Step.PREVIOUS -> backToHost()?.let { to -> hosts.returns { goTo(to) } } ?: goTo(Target.Back)

            BackOrder.Step.LEAVE -> activity.moveTaskToBack(true)
        }
    }

    // --- Lifecycle ---

    fun start() {
        started = true
        touchExploration.start()
        strip.started = true
        back.start()
    }

    fun stop() {
        started = false
        touchExploration.stop()
        strip.started = false
        back.stop()
        // Android may not tell of the end of a motion that nobody sees.
        keyboard.rest()
        update()
        store.flush()
    }

    /** Android wants memory back while the app is out of sight. */
    fun trim() = strip.trim()

    /** The phone's colours or its density may be others now. */
    fun configurationChanged() {
        if (disposed) return
        val now = resources.displayMetrics.density
        if (now == density) return strip.colors(ShellColors.of(activity))
        density = now
        showList(false)
        reveal = RevealGesture(now)
        letGo(strip)
        removeView(strip)
        front = null
        page = null
        strip = newStrip()
        strip.overview = ui.overview
        strip.verticalWorkspaces = workspaces.size > 1
        strip.above = bannerRoom.room
        strip.started = started
        addView(strip, 0, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        update()
        if (showing) show()
    }

    private fun letGo(s: StripView) {
        // First, as it ends a drag that the store would wait for.
        s.started = false
        s.dispose()
    }

    override fun dispose() {
        if (disposed) return
        disposed = true
        scope.cancel()
        back.stop()
        letGo(strip)
    }

    private companion object {
        const val TAG = "shell"
        const val FLOATING_CORNER_DP = 24
        const val WORKSPACE_SLIDE_DP = 64f

        /** How strong the overview's pane is until letting go would open it. */
        const val PANE_FAINT = 0.4f
        const val PANE_FADE_MS = 150L
        val SQUARE = CornerSize(0)

        /** The status bar, or a freeform window's caption. */
        val TOP_BARS = WindowInsets.Type.statusBars() or WindowInsets.Type.captionBar()
        val BARS = TOP_BARS or WindowInsets.Type.navigationBars()
    }
}
