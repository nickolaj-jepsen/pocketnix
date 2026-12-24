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
import dev.nickolaj.pocketnix.KnobRegistry
import dev.nickolaj.pocketnix.R
import dev.nickolaj.pocketnix.Vm
import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.WindowKind
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.core.requireFeature
import dev.nickolaj.pocketnix.coreui.Draw
import dev.nickolaj.pocketnix.coreui.LocalExtraKeysPill
import dev.nickolaj.pocketnix.coreui.MenuAction
import dev.nickolaj.pocketnix.coreui.PageView
import dev.nickolaj.pocketnix.coreui.PocketnixTheme
import dev.nickolaj.pocketnix.coreui.TouchExploration
import dev.nickolaj.pocketnix.gui.GuiFeature
import dev.nickolaj.pocketnix.gui.RevealGesture
import dev.nickolaj.pocketnix.terminal.TerminalFeature
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/**
 * The main screen as one strip of pages with a bar under it, over [vm]'s strip. The strip fills it, and the rest stands on
 * that: what the keyboard brings moves by translation, and the page in front is laid out anew once the keyboard is at rest.
 * The activity hands its lifecycle and keys on; everything is called on the main thread.
 */
@SuppressLint("ViewConstructor")
class ShellRoot(private val activity: ComponentActivity, private val vm: Vm) : FrameLayout(activity) {
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, e -> Log.e(TAG, "the shell failed", e) }
    )
    private val store = vm.strip
    private val terminal: TerminalFeature = vm.features.requireFeature()
    private val gui: GuiFeature = vm.features.requireFeature()
    private val back = ShellBack(activity, ::goBack)
    private val keys = ShellKeys(SHELL_MODIFIERS)
    private val held = HeldKeys()

    private var density = resources.displayMetrics.density
    private var reveal = RevealGesture(density)
    private var system = SystemInsets()
    private var edges = vm.settings[KnobRegistry.shellEdges]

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
    private var chrome by mutableStateOf(shellChrome(page = false, fullscreen = false, overview = false, barStays = false, typing = false))
    private var page by mutableStateOf<PageView?>(null)
    private var overview by mutableStateOf(false)

    /** The bar was swiped in over a page with the whole screen. */
    private var revealed by mutableStateOf(false)
    private var gap by mutableIntStateOf(0)

    /** A screen reader has the touches: a page with the whole screen keeps the bar, which nobody could swipe in, and ends over it. */
    private var exploring = false
    private val touchExploration = TouchExploration(activity) {
        exploring = it
        // It stands under the page then, not over it.
        if (it) revealed = false
        update()
    }

    /** The list of the pages is open. */
    private var list by mutableStateOf(false)
    private var listPlace by mutableStateOf(ListPlace())

    /** The keyboard came up in the overview, for its search field. */
    private var searching by mutableStateOf(false)

    /** The keyboard was up when the overview opened, and comes back once the strip lands on a page that wants it. */
    private var typed = false

    /** The keyboard was asked to come back, and Android hasn't told of it yet. */
    private var returning = false

    /** For [returnsTo]. */
    private val leftTyping = LeftTyping()

    /** The page a Back is on its way to, when the keyboard is to come back there. */
    private var returnsTo: Focus? = null

    /** Letting go of the strip now would open the overview, or it's open. */
    private var leansOut by mutableStateOf(false)

    /** Letting go of the bar now would hide the keyboard. */
    private var hides by mutableStateOf(false)

    /** The pane is made before it's first wanted, or a swipe up would drop frames over it. */
    private var paneMade by mutableStateOf(false)
    private var zoom = StripZoom()

    /** The overview was closed from its search, which covered the pages: the pane is gone at once. */
    private var searchLeft = false

    private val callbacks = object : StripCallbacks {
        override fun held() = store.send(StripEvent.Held)

        override fun settled(at: Focus) = store.send(StripEvent.Settled(at))

        override fun landed(at: Focus) {
            leftTyping.landed(at)
            page?.takeIf { typed || at == returnsTo }?.let {
                it.showKeyboard()
                returning = it.keepsKeyboard && !keyboard.stays
            }
            typed = false
            returnsTo = null
            store.send(StripEvent.Landed(at))
        }

        override fun go(to: Focus) = pick(to)

        override fun close(key: WindowKey) = closeWindow(key)

        override fun overview(open: Boolean, to: Focus) = showOverview(open, to)

        override fun zoom(zoom: StripZoom) {
            this@ShellRoot.zoom = zoom
            showPane()
        }

        override fun threshold(past: Boolean) = feel(past)

        override fun fullscreen(key: WindowKey, on: Boolean) = store.send(StripEvent.Fullscreen(key, on))

        override fun front(front: Front) = frontIs(front)

        override fun keyboard(stays: Boolean) {
            // The overview's search isn't typing on a page.
            leftTyping.leaving(typing && (typed || !overview))
            if (!stays) hideKeyboard()
        }
    }

    private val barActions = object : BarActions {
        /** What this drag puts away when it ends as a swipe down. */
        private var away = BackOrder.Step.DONE

        // The keyboard goes before the overview, which stays as it is then.
        private val zooms get() = !overview || away == BackOrder.Step.CLOSE_OVERVIEW

        override fun grab() {
            // The list, which stands over all of that, is gone by now.
            away = if (list) BackOrder.Step.DONE else BackOrder.swipeDown(overview, revealed, keyboard.target > 0)
            showList(false)
            strip.grab(BarGesture.WAY_DOWN_DP * density)
        }

        override fun drag(dx: Float, up: Float, down: Boolean) {
            strip.drag(dx, if (zooms) up else 0f)
            val now = down && away == BackOrder.Step.HIDE_KEYBOARD
            if (now == hides) return
            hides = now
            feel(now)
        }

        override fun release(vx: Float, up: Float, down: Boolean) {
            hides = false
            strip.release(vx, if (zooms) up else 0f)
            // The strip has closed the overview itself, or left it open.
            if (down && away != BackOrder.Step.CLOSE_OVERVIEW) take(away)
        }

        override fun cancel() {
            hides = false
            strip.cancel()
        }

        override fun go(page: Int) {
            val s = store.strip.value
            s.stops.getOrNull(page)?.let(s::target)?.let(::goTo)
        }

        override fun step(by: Int) = goTo(Target.Step(by))

        override fun lastUsed() {
            goTo(Target.LastUsed)
            showOverview(false)
        }

        override fun overview() = if (overview && store.strip.value.lastUsed != null) lastUsed() else showOverview(!overview)

        override fun list() = showList(!list)

        override fun keyboard() {
            showList(false)
            val p = page.takeIf { !overview }
            if (p != null) p.toggleKeyboard() else hideKeyboard()
        }

        override fun leaveFullscreen() = take(BackOrder.Step.LEAVE_FULLSCREEN)

        // A grant or a pushed disk tells nobody.
        override fun menuOpens() {
            showList(false)
            guard("shell: readiness") { vm.readiness.check() }
        }
    }

    private val listActions = object : PageListActions {
        override fun pick(at: Focus) = this@ShellRoot.pick(at)

        override fun close(key: WindowKey) = closeWindow(key)

        override fun newTerminal() = move(ShellMove.NewTerminal)

        override fun dismiss() = showList(false)
    }

    private var strip = newStrip()
    private val paneContent = composed(R.id.shell_pane) {
        val close = { guard("shell: closing the overview") { closeOverview() } }
        // Over the pages while it's searched: the keyboard leaves no room under them.
        val behind = if (searching) MaterialTheme.colorScheme.surfaceContainer else Color.Transparent
        // Takes the touches, which would go to the pages it covers.
        val touches = if (searching) Modifier.pointerInput(Unit) {} else Modifier
        if (paneMade) Box(Modifier.fillMaxSize().background(behind).then(touches), Alignment.BottomCenter) { OverviewPane(vm, overview, close, Modifier.fillMaxWidth()) }
    }
    private val pane = Pane()
    private val barView = composed(R.id.shell_bar) { Bar() }
    private val footer = composed(R.id.shell_footer) {
        val p = page
        if (p != null && chrome.footer) {
            key(p) {
                CompositionLocalProvider(LocalExtraKeysPill provides MaterialTheme.colorScheme.surfaceContainerHigh) {
                    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer)) { p.footer() }
                }
            }
        }
    }
    private val banners = composed(R.id.shell_banners) { BannerOverlay(vm, Modifier.fillMaxWidth()) }
    private val listView = composed(R.id.shell_list) { if (list) PageList(vm, listPlace, listActions) }
    private val dialogs = composed(R.id.shell_dialogs) { Dialogs() }

    init {
        addView(strip, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(pane, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(barView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        // Over the bar's gap, which it may cover.
        addView(footer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        addView(banners, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP))
        // Over the bar too, which it leaves free where it can.
        addView(listView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        listView.visibility = GONE
        // Dialogs have windows of their own.
        addView(dialogs, LayoutParams(0, 0))
        pane.addView(paneContent)
        // Not gone: it's laid out by the time a swipe shows it.
        pane.visibility = INVISIBLE
        footer.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            // Not now: it lays the page in front out again, and this is a layout.
            if (bottom - top != oldBottom - oldTop) post { guard("shell: the footer's height") { update() } }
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
        val launcher = composed(R.id.shell_launcher) { Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) { LauncherPage(vm, Modifier.fillMaxSize()) } }
        return StripView(activity, launcher, ShellColors.of(activity), callbacks, density)
    }

    @Composable
    private fun Bar() {
        // Over a page it has nothing behind it that it could be a part of.
        val shape = RoundedCornerShape(if (revealed) FLOATING_CORNER_DP.dp else 0.dp).copy(bottomStart = SQUARE, bottomEnd = SQUARE)
        Column(Modifier.clip(shape).background(MaterialTheme.colorScheme.surfaceContainer)) {
            ShellBar(bar, barActions, ::menu, lit = leansOut, keyboard = chrome.keyboard, hides = hides, exit = chrome.exit)
            // Takes the touches, which would go to the page under it.
            Spacer(Modifier.fillMaxWidth().height(with(LocalDensity.current) { gap.toDp() }).pointerInput(Unit) {})
        }
    }

    @Composable
    private fun Dialogs() {
        val list by vm.ui.dialogs.collectAsState()
        // A dialog lasts as long as the screen it opened on.
        DisposableEffect(vm) { onDispose { guard("shell: dismissing the dialogs") { vm.ui.dialogs.value.forEach { it.dismiss() } } } }
        for (d in list) key(d.id) { d.content.Draw() }
    }

    private fun menu(): List<MenuAction> {
        // The overview shows many pages, and none of them is in front.
        val window = store.strip.value.focusedKey?.takeIf { !overview }?.let { store.entries.value[it] }
        val own = window?.let { w -> guard("building the menu of ${w.title}", emptyList()) { w.menu() } }
        return shellMenu(own.orEmpty(), vm.ui.menuEntries.value, guestRow(vm.active.guest.value.name, vm.status.value))
    }

    // --- The strip ---

    /** Follows the strip from now on. Once: it starts with the first insets, or the pages would be laid out twice. */
    private fun begin() {
        if (showing || disposed) return
        showing = true
        fun <T> follow(flow: Flow<T>, take: (T) -> Unit) = scope.launch { flow.collect { guard("shell") { take(it) } } }
        follow(store.strip) { show() }
        follow(store.entries) { show() }
        // The person asked for a page by other means than the strip's, as in a dialog: to see it, not its card.
        follow(terminal.tabs.picks.drop(1)) { pick ->
            // Later: the page may take a moment to reach the strip.
            if (pick?.byGuest == false) post { guard("shell: closing the overview") { if (overview) closeOverview() } }
        }
        follow(vm.settings.flow(KnobRegistry.shellEdges)) {
            edges = it
            update()
        }
        Looper.myQueue().addIdleHandler {
            paneMade = true
            false
        }
    }

    private fun show() {
        strip.show(store.strip.value, store.entries.value)
        // Showing it can have changed it.
        bar = barState(store.strip.value, store.entries.value, overview)
    }

    private fun goTo(to: Target) {
        showList(false)
        store.send(StripEvent.Go(to, By.USER))
    }

    /** Goes to page [to], out of the overview too. */
    private fun pick(to: Focus) {
        store.strip.value.target(to)?.let(::goTo)
        showOverview(false)
    }

    private fun showList(open: Boolean) {
        if (list == open) return
        // The toolbar and the handles are in windows of their own, which would stay over the list.
        if (open) page?.endSelection()
        list = open
        listView.visibility = if (open) VISIBLE else GONE
        // A screen reader is to stay in the list and on the bar. The strip itself is no thing to it either way.
        val behind = if (open) IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else IMPORTANT_FOR_ACCESSIBILITY_AUTO
        for (v in listOf(pane, footer, banners)) v.importantForAccessibility = behind
        strip.importantForAccessibility = if (open) behind else IMPORTANT_FOR_ACCESSIBILITY_NO
        lift()
    }

    private fun closeWindow(key: WindowKey) = guard("shell: closing a window") { store.entries.value[key]?.close?.invoke() }

    private fun frontIs(f: Front) {
        if (f.at != front?.at || !f.fullscreen) revealed = false
        front = f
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
        if (overview == open) return
        if (open) typed = typing
        overview = open
        store.send(StripEvent.Browse(open))
        searchLeft = searching
        searching = false
        // Off to another page, the bar stays while the strip flies from one with the whole screen.
        revealed = !open && front?.let { it.fullscreen && it.at != to } == true
        // Before the strip flies back: with animations off that lands at once, and may bring the keyboard in again.
        if (!open) hideKeyboard()
        strip.overview = open
        if (open) hideKeyboard()
        bar = barState(store.strip.value, store.entries.value, open)
        update()
    }

    private inner class Pane : FrameLayout(activity) {
        private var taking = false

        // Before the overview is open and once it closes, the touches are the strip's.
        override fun dispatchTouchEvent(e: MotionEvent): Boolean {
            if (e.actionMasked == MotionEvent.ACTION_DOWN) taking = overview
            return taking && super.dispatchTouchEvent(e)
        }
    }

    /** Draws the pane as the strip's zoom has it. It changes nothing about the layout, as it can come in one. */
    private fun showPane() {
        val look = paneLook(overview, searching, zoom, pane.top)
        if (overview || !zoom.out) searchLeft = false
        val shown = look.shown && !searchLeft
        if (shown) paneMade = true
        if (shown != pane.isVisible) {
            pane.animate().cancel()
            pane.alpha = if (leansOut) 1f else PANE_FAINT
            pane.isInvisible = !shown
        }
        pane.clipBounds = if (look.hidden > 0) Rect(0, look.hidden, pane.width, pane.height.coerceAtLeast(look.hidden)) else null
        if (look.strong != leansOut) {
            leansOut = look.strong
            pane.animate().alpha(if (leansOut) 1f else PANE_FAINT).setDuration(PANE_FADE_MS)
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
        if (keyboard.target > 0) returning = false
        searching = keyboard.target > 0 && (searching || (overview && before == 0))
        update()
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

    /** The keyboard is up on a page, or will be. */
    private val typing get() = typed || returning || keyboard.stays

    private fun hideKeyboard() {
        if (keyboard.target == 0 && !returning) return
        returning = false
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
        chrome = shellChrome(page != null, fullscreen, overview, barStays = revealed || exploring, typing = keyboard.typing)
        normal = shellInsets(system, density, fullscreen = false, edges)
        full = shellInsets(system, density, fullscreen = true, edges)
        val now = if (fullscreen) full else normal
        gap = normal.padding.bottom
        systemBars(now)
        strip.edges = now.edges
        val over = normal.padding.bottom + barHeight
        strip.room(normal.padding.copy(bottom = over), if (exploring) full.padding.copy(bottom = over) else full.padding)

        val placed = listOf(
            barView.margins(normal.padding.left, 0, normal.padding.right, 0),
            footer.margins(normal.padding.left, 0, normal.padding.right, 0),
            banners.margins(now.padding.left, now.padding.top, now.padding.right, 0),
            arrangeOverview(height)
        )
        if (true in placed) requestLayout()
        barView.visibility = if (chrome.bar) VISIBLE else GONE
        if (!chrome.bar) showList(false)
        showPane()
        lift()
        // A page is laid out for where the keyboard ends up, and not on its way.
        keyboard.taken?.let { strip.covered = if (overview || it == 0) 0 else coveredHeight(it, footerHeight, freeUnder(fullscreen, exploring, normal.padding, full.padding)) }
    }

    private val barHeight: Int get() = (BAR_HEIGHT_DP * density).roundToInt()

    private val footerHeight: Int get() = if (chrome.footer) footer.height else 0

    private fun lift() {
        val up = lift(keyboard.now, keyboard.open, footerHeight, normal.padding.bottom)
        barView.translationY = -up.bar.toFloat()
        footer.translationY = -up.footer.toFloat()
        if (list) listPlace = listPlace(height, normal.padding, normal.padding.bottom + barHeight + up.bar, keyboard.now, density)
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
        val plan = overviewPlan((height - pad.top - pad.bottom - barHeight).coerceAtLeast(0), density)
        strip.overviewTop = plan.cards
        return if (searching) {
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
        if (changed && list) guard("shell: the list's place") { lift() }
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
                revealed = true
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
        reveal.stop()
        // The touch is the list's, or the bar's.
        if (list) return
        if (front?.fullscreen != true || overview || exploring) return
        if (!revealed) {
            val finger = !e.isFromSource(InputDevice.SOURCE_MOUSE) && e.getToolType(0) != MotionEvent.TOOL_TYPE_MOUSE
            reveal.down(e.x, e.y, height.toFloat(), system.mandatoryGestures.bottom, finger)
        } else if (e.y < barView.y) {
            // The person is back at the page.
            revealed = false
            update()
        }
    }

    // A page that scrolls mustn't keep the bar from coming. And Compose asks for the whole of a drag on the bar, which would
    // hide a second finger from here.
    override fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
        if (!disallowIntercept || !(reveal.waiting || strip.dragging)) super.requestDisallowInterceptTouchEvent(disallowIntercept)
    }

    /** A key before any view gets it; whether it's the shell's. */
    fun key(e: KeyEvent): Boolean {
        val down = e.action == KeyEvent.ACTION_DOWN
        if (!down && e.action != KeyEvent.ACTION_UP) return false
        return when (val r = keys.key(e.keyCode, down, e.repeatCount > 0, modifiersOf(e.metaState))) {
            KeyResult.Pass -> {
                held.passed(e.keyCode, e.scanCode, down)
                false
            }

            KeyResult.Swallow -> true

            is KeyResult.Act -> {
                for (k in held.release(r.release, e.metaState)) {
                    dispatchKeyEvent(KeyEvent(e.downTime, e.eventTime, KeyEvent.ACTION_UP, k.code, 0, k.metaState, e.deviceId, k.scanCode, 0, e.source))
                }
                shellMove(r.action, store.strip.value, overview)?.let(::move)
                true
            }
        }
    }

    private fun move(m: ShellMove) {
        when (m) {
            is ShellMove.Go -> goTo(m.to)
            is ShellMove.Overview -> showOverview(m.open)
            ShellMove.NewTerminal -> if (terminal.openTab() != null) closeOverview()
            is ShellMove.Close -> closeWindow(m.key)
            is ShellMove.Fullscreen -> gui.backends.setFullscreen(m.key, m.on)
        }
    }

    private fun goBack() {
        strip.arrive()
        val s = store.strip.value
        // On the way to another page, the one with the whole screen is behind the person.
        val fullscreen = front?.let { it.fullscreen && it.at == strip.heading } == true
        val closes = keyboard.target > 0 && !system.backGesture
        take(BackOrder.step(s.before != null, list, overview, fullscreen, closes) { page?.endSelection() == true })
    }

    private fun goBefore() {
        val s = store.strip.value
        // Terminals pass the keyboard on as it is, and there the person has put it away.
        val terminal = front?.at?.let(s::keyAt)?.kind.let { it == WindowKind.TERMINAL || it == WindowKind.CONSOLE }
        returnsTo = s.before?.takeIf { !terminal && it in leftTyping }
        goTo(Target.Back)
    }

    private fun take(step: BackOrder.Step) {
        when (step) {
            BackOrder.Step.DONE -> {}

            BackOrder.Step.CLOSE_LIST -> showList(false)

            BackOrder.Step.HIDE_KEYBOARD -> hideKeyboard()

            // Wherever the person has looked since.
            BackOrder.Step.CLOSE_OVERVIEW -> store.strip.value.let { s -> s.from?.takeIf { it != s.focus && it in s.stops }?.let(::pick) ?: showOverview(false) }

            BackOrder.Step.HIDE_BAR -> {
                revealed = false
                update()
            }

            BackOrder.Step.LEAVE_FULLSCREEN -> front?.at?.let(store.strip.value::keyAt)?.let {
                gui.backends.setFullscreen(it, false)
                // A page without a view passes nothing on.
                store.send(StripEvent.Fullscreen(it, false))
            }

            BackOrder.Step.PREVIOUS -> goBefore()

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
        strip.overview = overview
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

    /** Lets go of every page, for good. */
    fun dispose() {
        if (disposed) return
        disposed = true
        scope.cancel()
        back.stop()
        letGo(strip)
    }

    private companion object {
        const val TAG = "shell"
        const val FLOATING_CORNER_DP = 24

        /** How strong the overview's pane is until letting go would open it. */
        const val PANE_FAINT = 0.4f
        const val PANE_FADE_MS = 150L
        val SQUARE = CornerSize(0)

        /** The status bar, or a freeform window's caption. */
        val TOP_BARS = WindowInsets.Type.statusBars() or WindowInsets.Type.captionBar()
        val BARS = TOP_BARS or WindowInsets.Type.navigationBars()
    }
}
