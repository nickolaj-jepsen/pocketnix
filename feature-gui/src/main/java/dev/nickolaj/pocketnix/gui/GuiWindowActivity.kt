package dev.nickolaj.pocketnix.gui

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.view.PointerIcon
import android.view.View
import android.view.WindowInsetsController
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBarsIgnoringVisibility
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.nickolaj.pocketnix.core.AppForeground
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.featureHost
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.core.guestLifecycle
import dev.nickolaj.pocketnix.core.mainActivityIntent
import dev.nickolaj.pocketnix.core.requireFeature
import dev.nickolaj.pocketnix.coreui.ExtraKeysBar
import dev.nickolaj.pocketnix.coreui.MenuAction
import dev.nickolaj.pocketnix.coreui.PocketnixTheme
import dev.nickolaj.pocketnix.coreui.TouchExploration
import dev.nickolaj.pocketnix.coreui.extraKeyRows
import java.util.UUID
import kotlin.math.max
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What a launch asks of the active guest. */
internal sealed interface LaunchGuest {
    data object Active : LaunchGuest

    /** The app is [to]'s, which isn't active. */
    data class Other(val to: GuestRecord) : LaunchGuest

    /** The app's guest was removed. */
    data object Gone : LaunchGuest
}

/** What a switch away from [active] ends, for a question that asks first. */
fun switchEnds(active: GuestRecord): String = "${active.name}'s tabs and windows end."

/**
 * A guest window popped out of the strip: its own document task, so it has
 * its own Recents card and, docked, its own freeform window. The session
 * owns the window; this only shows it while Android keeps the activity.
 *
 * Opened for an app instead (a home-screen shortcut, `ControlActivity`), it
 * first shows a splash: it boots the VM if needed, launches the app and
 * gives way to the window the launch opens in the strip, or to the app's newest
 * if it has one. A popped-out window without an activity it shows itself.
 *
 * On a monitor ([dock]) the window shows in a presentation there, and this
 * is its trackpad, keyboard and menu on the phone.
 */
class GuiWindowActivity :
    ComponentActivity(),
    WindowHost {
    override var windowId = 0
        private set
    private var bound = false
    private var closedByGuest = false
    override var surface: WindowSurface? = null
        private set
    private val handler = Handler(Looper.getMainLooper())
    private var focused = false
    private var started = false

    private val presentationHost = WindowPresentationHost(
        activity = this,
        gui = ::gui,
        isBound = { bound },
        isStarted = { started },
        currentSurface = { surface },
        newRemoteSurface = ::newSurface,
        show = ::show,
        showHere = ::showHere,
        applyFullscreen = ::applyFullscreen
    )

    // The client's cursor, for the surface a move to or from a monitor makes.
    private var cursorName = "default"

    private var barTitle by mutableStateOf("")
    private var fullscreen by mutableStateOf(false)

    // A full-screen window's bar was swiped in over it.
    private var barRevealed by mutableStateOf(false)
    private val hiddenBar = object : WindowSurface.HiddenBar {
        override val shown get() = barRevealed

        override fun show() {
            barRevealed = true
        }

        override fun hide() {
            barRevealed = false
        }
    }

    // A full-screen window keeps its bar, as nobody could swipe it in.
    private var exploring by mutableStateOf(false)
    private val touchExploration = TouchExploration(this) {
        exploring = it
        applyFullscreen()
    }

    /** The bar's keyboard button does this; without it the bar has none. */
    internal var keyboardAction by mutableStateOf<(() -> Unit)?>(null)

    // Redraws the extra keys row when its modifiers change.
    private var modifierRevision by mutableIntStateOf(0)

    // A launch's splash, until it's bound to the window.
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, e -> Log.e(TAG, "splash failed", e) }
    )
    private var target: AppTarget? = null
    private var launch: Launch? = null
    private var watch: Job? = null
    private var splash: SplashView? = null
    private var stale: Runnable? = null

    /** What [onceStarted] holds back for [onStart]. */
    private var atStart: (() -> Unit)? = null

    private val feature: GuiFeature get() = requireFeature()
    private val gui: GuiSession get() = feature.session

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        onBackPressedDispatcher.addCallback(this) { if (fullscreen && !presentationHost.docked) fullscreen(false) else minimize() }
        // The window's view is a text editor to Android, which would otherwise show the keyboard on opening it.
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        target = intent.data?.let(::parseApp)
        if (target != null) {
            guard("splash: create") { createLaunch(savedInstanceState) }
            return
        }
        val window = intent.data?.let(::parse)
        // A card from an earlier session, or a window that closed while its notification waited.
        if (window == null || !gui.bind(this, taskId, window.first, window.second)) {
            finishAndRemoveTask()
            return
        }
        showWindow(window.second)
    }

    /** Shows bound window [id] in place of anything this showed before. */
    private fun showWindow(id: Int) {
        windowId = id
        bound = true
        splash = null
        watch?.cancel()
        launch?.let {
            gui.disown(it.id, this)
            gui.launches.forget(it.id)
        }
        launch = null
        showHere()
        if (gui.fullscreen(id)) fullscreen(true)
        // It left the strip for the monitor, or Android made this activity anew.
        gui.monitorOf(id)?.let { m -> guard("window ${id.u}: monitor") { dock(m) } }
    }

    private fun showHere() = newSurface(this).let { show(it, it.root) }

    private fun newSurface(context: Context, remote: WindowSurface.Remote? = null): WindowSurface {
        lateinit var s: WindowSurface
        // A replaced surface is destroyed after its successor is in place, and mustn't take that one's layers along.
        s = WindowSurface(context, gui, this, { bound && surface === s }, remote) { attached ->
            WindowSurface.Flags(
                focused = focused && attached,
                visible = attached && (started || presentationHost.docked),
                maximized = presentationHost.docked || !isInMultiWindowMode,
                fullscreen = fullscreen
            )
        }
        return s
    }

    /** Makes [s] what shows the window, with [content] on the phone. */
    private fun show(s: WindowSurface, content: View) {
        surface = s
        keyboardAction = s.ime::toggleKeyboard
        s.ime.onModifiers = { modifierRevision++ }
        setContent {
            // Keyed, as Compose would keep the last content's view otherwise.
            PocketnixTheme { key(s) { WindowContent(s, content) } }
        }
        cursor(cursorName)
        toplevelChanged()
        // The activity started before its window existed.
        if (started) s.pushState()
        if (focused) s.input.focused()
    }

    /** Shows the window on [m], and its trackpad here; on a monitor that can't take it, says so and leaves it here. */
    internal fun dock(m: Monitor) = presentationHost.dock(m)

    /** Brings the window back from its monitor; nothing when it's on none. */
    internal fun undock() = presentationHost.undock()

    /**
     * The window, or its trackpad while it's on a monitor, and the bar under
     * it; a full-screen window's bar shows over it only while revealed, but
     * for a screen reader. While the phone keyboard is up, the extra keys row
     * sits above it in the bar's place.
     */
    @Composable
    private fun WindowContent(s: WindowSurface, content: View) {
        val density = LocalDensity.current
        val config by featureHost.control.config.collectAsState()
        val imeBottom = WindowInsets.ime.getBottom(density)
        val insets = WindowInsets.systemBars.union(WindowInsets.displayCutout)
        val barsBottom = insets.getBottom(density)
        val typing = imeBottom > 0
        var typingRowHeight by remember { mutableIntStateOf(0) }
        val typingRow: (@Composable () -> Unit)? = if (typing) {
            {
                modifierRevision.let {}
                // The bar is dark whatever the system theme.
                CompositionLocalProvider(LocalContentColor provides BAR_TEXT) {
                    ExtraKeysBar(
                        rows = extraKeyRows(config),
                        modifiers = s.ime.modifiers,
                        revision = modifierRevision,
                        onKey = s.ime::extraKey,
                        onKeyboard = s.ime::toggleKeyboard,
                        background = BAR_BACKGROUND
                    )
                }
            }
        } else {
            null
        }
        val covered = fullscreen && !s.onMonitor && !exploring
        // The fit measures the window as if the keyboard and the row above it weren't there.
        val barPx = if (covered) 0 else with(density) { BAR_HEIGHT.dp.roundToPx() }
        val keyboard = if (typing) max(0, imeBottom - barsBottom) + max(0, typingRowHeight - barPx) else 0
        SideEffect { if (!s.onMonitor) s.keyboardHeight = keyboard }
        LaunchedEffect(typing) { if (!typing) s.ime.keyboardHidden() }
        val bar: @Composable () -> Unit = {
            WindowBar(barTitle, keyboardAction, typingRow, menu = ::menu, onLeaveFullscreen = if (fullscreen && !s.onMonitor) ({ fullscreen(false) }) else null)
        }
        // Edge to edge is enforced: keep the guest's window out from under the bars, cutout, caption and keyboard.
        Column(
            Modifier
                .fillMaxSize()
                .background(Color.Black)
                .windowInsetsPadding(insets.union(WindowInsets.ime))
        ) {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                AndroidView(factory = { content }, modifier = Modifier.fillMaxSize())
                if (covered && barRevealed && !typing) RevealedBar(Modifier.align(Alignment.BottomCenter), bar)
            }
            if (!covered || typing) {
                Box(Modifier.onSizeChanged { if (typing) typingRowHeight = it.height }) { bar() }
            }
        }
    }

    /** A full-screen window's [bar], over Android's own that came with the same swipe. */
    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun RevealedBar(modifier: Modifier, bar: @Composable () -> Unit) {
        val under = WindowInsets.navigationBarsIgnoringVisibility
        // It takes the touches, which would go to the window and hide it.
        Box(modifier.background(BAR_BACKGROUND).pointerInput(Unit) {}.windowInsetsPadding(under)) { bar() }
    }

    private fun menu(): List<MenuAction> {
        val id = windowId
        val onMonitor = presentationHost.docked
        val extra = buildList {
            if (onMonitor) {
                add(MenuAction(SHOW_ON_PHONE) { undock() })
            } else if (gui.canShowOnMonitor) {
                add(MenuAction(SHOW_ON_MONITOR) { gui.showOnMonitor(id) })
            }
            if (fullscreen) add(MenuAction(LEAVE_FULL_SCREEN) { fullscreen(false) })
            add(MenuAction(MOVE_TO_SHELL) { gui.popIn(id) })
        }
        return windowMenu(gui, id, extra, onMonitor)
    }

    // --- A launch's splash ---

    private fun createLaunch(saved: Bundle?) {
        val savedWindow = saved?.getInt(KEY_WINDOW) ?: 0
        val savedLaunch = saved?.getString(KEY_LAUNCH)?.let { gui.launches[it] }
        showSplash()
        when {
            savedWindow != 0 && gui.bindLaunched(this, savedWindow) -> showWindow(savedWindow)

            savedLaunch != null -> onceStarted { follow(savedLaunch) }

            // A card whose VM (and so its window or launch) died with the app: Recents restoring it, or a tap
            // on its pin reusing it, which follows as a new intent.
            saved != null || intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0 -> {
                Log.i(TAG, "a stale launch card for ${target?.app}; removing it")
                stale = Runnable { finishAndRemoveTask() }.also { handler.post(it) }
            }

            else -> onceStarted(::startLaunch)
        }
    }

    /** Runs [block] once Android lets this bring another window forward. */
    private fun onceStarted(block: () -> Unit) {
        if (started) block() else atStart = block
    }

    private fun showSplash() {
        val t = target ?: return
        val app = gui.catalog.app(t.app)
        val label = app?.label ?: t.app
        val icon = app?.let { iconBitmap(it) }
        val v = SplashView(this, onCancel = ::cancelLaunch, onRetry = ::startLaunch, onClose = ::finishAndRemoveTask)
        v.app(label, icon)
        splash = v
        setContentView(v)
        title = label
        @Suppress("DEPRECATION")
        setTaskDescription(ActivityManager.TaskDescription(label, icon))
    }

    /** Boots the VM if it's off, and launches the app, or raises it if it's open; again after a failure. */
    private fun startLaunch() {
        val t = target ?: return
        watch?.cancel()
        launch?.let {
            gui.launches.cancel(it.id)
            gui.disown(it.id, this)
            gui.launches.forget(it.id)
        }
        val active = featureHost.guest.value
        when (val g = launchGuest(t.guest, active, guestLifecycle.guests.value)) {
            LaunchGuest.Active -> {}

            LaunchGuest.Gone -> {
                splash?.show(SplashStatus("The guest this app belongs to was removed from pocketnix.", failed = true))
                return
            }

            is LaunchGuest.Other -> {
                askSwitch(active, g.to)
                return
            }
        }
        when (val o = gui.openApp(t.app, t.action, newWindow = t.newWindow)) {
            is AppOpening.Raised -> finishAndRemoveTask()
            is AppOpening.Missing -> splash?.show(cantStart(guestLifecycle.status.value.boots, o.requirements.map { it.id }))
            is AppOpening.Launched -> follow(o.launch)
        }
    }

    /** This app is another guest's: a switch ends what runs on [active], so it asks. */
    private fun askSwitch(active: GuestRecord, to: GuestRecord) {
        guestLifecycle.switchBlocked()?.let { why ->
            splash?.show(SplashStatus(why, failed = true))
            return
        }
        AlertDialog.Builder(this)
            .setMessage("This app is on ${to.name}. Switch to it? ${switchEnds(active)}")
            .setPositiveButton("Switch") { _, _ ->
                splash?.show(SplashStatus("Switching to ${to.name}…"))
                scope.launch {
                    if (guestLifecycle.activateAndWait(to.id, featureHost.guest)) {
                        startLaunch()
                    } else {
                        splash?.show(SplashStatus(guestLifecycle.switchBlocked() ?: "${to.name} can't be switched to.", failed = true, canRetry = true))
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel) { _, _ -> finishAndRemoveTask() }
            .setOnCancelListener { finishAndRemoveTask() }
            .show()
    }

    private fun follow(l: Launch) {
        launch = l
        gui.own(l.id, this)
        val name = gui.catalog.app(l.app)?.label ?: l.app
        watch?.cancel()
        watch = scope.launch {
            val vmFlows = combine(guestLifecycle.status, featureHost.control.config, gui.ready) { guest, cfg, ready ->
                { ls: LaunchState -> splashStatus(name, guest, cfg?.gui?.enable, ready, ls, guiSwitch = feature.managedGuest.switchFor(cfg?.managedFlake != null)) }
            }
            launch { desktopInstead(feature.backends.active.first { it.launcher == null }) }
            combine(vmFlows, l.state) { status, ls -> status(ls) to ls }.collect { (status, ls) ->
                when (ls) {
                    is LaunchState.Opened -> {
                        awaitRaisable(ls.window)
                        bindTo(ls.window, opened = true)
                    }

                    is LaunchState.Activated -> {
                        awaitRaisable(ls.window)
                        bindTo(ls.window, opened = false)
                    }

                    else -> splash?.show(status)
                }
            }
        }
    }

    /** Waits while [window] can't be brought forward, as with the screen off: whether the user left the splash shows after. */
    private suspend fun awaitRaisable(window: Int) {
        // Posted, so an activity that comes into sight has finished its onStart.
        withContext(Dispatchers.Main) { gui.awaitRaisable(window, AppForeground.process.visible) }
    }

    /** A pinned app of a guest whose apps start inside its desktop: there's nothing to launch, so the desktop opens. */
    private fun desktopInstead(desktop: GuiBackend) {
        desktop.open()
        startActivity(mainActivityIntent().addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        cancelLaunch()
    }

    /** The launch ended with [window], which it [opened] or activated: show it here, or bring forward what shows it instead. */
    private fun bindTo(window: Int, opened: Boolean) {
        if (bound) return
        if (gui.bindLaunched(this, window)) {
            showWindow(window)
        } else {
            gui.raiseLaunched(window, opened, watching = started)
            finishAndRemoveTask()
        }
    }

    private fun cancelLaunch() {
        launch?.let { gui.launches.cancel(it.id) }
        finishAndRemoveTask()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        guard("splash: new intent") {
            if (bound || target == null) return@guard
            val pending = stale
            if (pending != null) {
                // A tap on the pin of a stale card: launch after all.
                handler.removeCallbacks(pending)
                stale = null
                onceStarted(::startLaunch)
            } else if (launch?.state?.value is LaunchState.Failed) {
                onceStarted(::startLaunch)
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (bound && target != null) outState.putInt(KEY_WINDOW, windowId)
        launch?.let { outState.putString(KEY_LAUNCH, it.id) }
    }

    private fun iconBitmap(app: AppEntry): Bitmap? = gui.catalog.icon(app.icon, gui.iconSize(large = true))?.let { BitmapFactory.decodeFile(it.path) }

    override fun onStart() {
        super.onStart()
        started = true
        touchExploration.start()
        surface?.pushState()
        atStart?.let {
            atStart = null
            guard("splash: start", it)
        }
    }

    override fun onResume() {
        super.onResume()
        presentationHost.undockIfCovered()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        presentationHost.undockIfCovered()
    }

    override fun onStop() {
        started = false
        touchExploration.stop()
        surface?.pushState()
        super.onStop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) feature.windowFocused { getSystemService(ClipboardManager::class.java)?.primaryClip?.takeIf { it.itemCount > 0 } }
        // Kept on a splash too: the window it becomes has the focus it had.
        focused = hasFocus
        val s = surface ?: return
        s.ime.windowFocus(hasFocus)
        s.pushState()
        if (hasFocus) s.input.focused()
    }

    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        surface?.pushState()
    }

    @SuppressLint("RestrictedApi") // Activity's dispatchKeyEvent is public; lint sees ComponentActivity's @RestrictTo override
    override fun dispatchKeyEvent(event: KeyEvent): Boolean = guard("window ${windowId.u}: key", false) { bound && surface?.key(event) == true } || super.dispatchKeyEvent(event)

    override fun onDestroy() {
        scope.cancel()
        launch?.let {
            // Closed while waiting: the user doesn't want it any more.
            if (isFinishing) {
                gui.launches.cancel(it.id)
                gui.launches.forget(it.id)
            }
            gui.disown(it.id, this)
        }
        if (bound) {
            surface?.release()
            // Finishing without the guest asking: the user closed it (caption X, a Recents swipe).
            gui.unbind(this, userClosed = isFinishing && !closedByGuest && !isChangingConfigurations)
        }
        presentationHost.drop()
        super.onDestroy()
    }

    /** The guest unmapped the window, or it moved to the strip: the task goes without the client hearing of it. */
    override fun dismiss() {
        closedByGuest = true
        presentationHost.drop()
        finishAndRemoveTask()
    }

    /** To the back, except from a monitor: there the request isn't about this screen, and a Back gesture is a trackpad's slip. */
    override fun minimize() {
        if (!presentationHost.docked) moveTaskToBack(true)
    }

    /** Full screen hides the system bars and the window's own, until a swipe up from the bottom edge or Back; on a monitor only the client changes. */
    override fun fullscreen(on: Boolean) {
        if (!bound || fullscreen == on) return
        fullscreen = on
        gui.fullscreenChanged(windowId, on)
        barRevealed = false
        applyFullscreen()
        surface?.pushState()
    }

    private fun applyFullscreen() {
        val on = fullscreen && !presentationHost.docked
        window.insetsController?.let {
            val bars = android.view.WindowInsets.Type.systemBars()
            if (on) {
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                it.hide(bars)
            } else {
                it.show(bars)
            }
        }
        surface?.hiddenBar = hiddenBar.takeIf { on && !exploring }
    }

    override fun toplevelChanged() {
        if (!bound) return
        val t = gui.title(windowId)
        title = t
        barTitle = t
        val icon = gui.appOf(windowId)?.let(::iconBitmap)
        @Suppress("DEPRECATION") // The Builder takes an icon only as a resource.
        setTaskDescription(ActivityManager.TaskDescription(t, icon))
        surface?.refresh()
    }

    override fun settingsChanged() {
        surface?.refresh()
    }

    override fun cursor(name: String) {
        cursorName = name
        surface?.view?.pointerIcon = PointerIcon.getSystemIcon(this, pointerType(name))
        surface?.cursor(name)
    }

    /** An app-list entry to launch, and the action ("" for none). [newWindow]: though the app has one open. */
    internal data class AppTarget(val app: String, val action: String, val guest: String = GuestRecord.LOCAL_ID, val newWindow: Boolean = false)

    companion object {
        internal const val SCHEME = "pocketnix-gui"
        private const val TAG = "GuiWindowActivity"
        private const val KEY_WINDOW = "window"
        private const val KEY_LAUNCH = "launch"
        private const val GUEST_PARAM = "guest"
        private const val NEW_PARAM = "new"

        /**
         * Launches entry [app] ([action] "" for none) on a splash that gives way
         * to its window. The same entry and action share a task, so a second tap
         * while the splash shows brings it forward;
         * [newWindow] always starts another. It's guest [guest]'s app; the
         * local guest's URI names none, as it did before guest records.
         */
        fun appIntent(context: Context, app: String, action: String = "", newWindow: Boolean = false, guest: String = GuestRecord.LOCAL_ID): Intent {
            val uri = Uri.Builder().scheme(SCHEME).authority("app").appendPath(app)
                .apply { if (action.isNotEmpty()) appendQueryParameter("action", action) }
                .apply { if (newWindow) appendQueryParameter(NEW_PARAM, UUID.randomUUID().toString()) }
                .apply { if (guest != GuestRecord.LOCAL_ID) appendQueryParameter(GUEST_PARAM, guest) }
                .build()
            return Intent(Intent.ACTION_VIEW, uri, context, GuiWindowActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NEW_DOCUMENT)
        }

        /** An app URI's entry and action. */
        internal fun parseApp(uri: Uri): AppTarget? = appTarget(uri.scheme, uri.host, uri.pathSegments, uri::getQueryParameter)

        /** The entry and action of an app URI in parts. One that names no guest (every pin from before guest records) is the local guest's. */
        internal fun appTarget(scheme: String?, host: String?, path: List<String>, query: (String) -> String?): AppTarget? {
            if (scheme != SCHEME || host != "app") return null
            val app = path.singleOrNull()?.takeIf(::validAppId) ?: return null
            return AppTarget(app, query("action").orEmpty(), query(GUEST_PARAM) ?: GuestRecord.LOCAL_ID, newWindow = query(NEW_PARAM) != null)
        }

        /** What [wanted], a launch's guest, asks of an app on [active] among [guests]. */
        internal fun launchGuest(wanted: String, active: GuestRecord, guests: List<GuestRecord>): LaunchGuest = when {
            wanted == active.id -> LaunchGuest.Active
            else -> guests.firstOrNull { it.id == wanted }?.let { LaunchGuest.Other(it) } ?: LaunchGuest.Gone
        }

        /** Whether a task's base intent is a launch's, which shows its window under the app's URI. */
        internal fun isLaunchTask(t: ActivityManager.AppTask): Boolean = runCatching { t.taskInfo.baseIntent.data?.let(::parseApp) != null }.getOrDefault(false)

        /** Opens (or brings back) the task of toplevel [id]: one document per window, deduplicated by its URI. */
        fun intent(context: Context, instance: String, id: Int): Intent = Intent(context, GuiWindowActivity::class.java)
            .setData(windowUri(instance, id))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NEW_DOCUMENT)

        /** A window URI's compositor instance and toplevel id. */
        fun parse(uri: Uri): Pair<String, Int>? {
            if (uri.scheme != SCHEME || uri.host != "window") return null
            val seg = uri.pathSegments
            if (seg.size != 2) return null
            val id = seg[1].toLongOrNull()?.takeIf { it in 1..0xffffffffL } ?: return null
            return seg[0] to id.toInt()
        }

        /** Removes the window tasks [which] picks. */
        fun removeTasks(context: Context, which: (ActivityManager.AppTask) -> Boolean) {
            val am = context.getSystemService(ActivityManager::class.java)
            for (t in am.appTasks) runCatching { if (t.windowId != 0 && which(t)) t.finishAndRemoveTask() }
        }

        internal fun pointerType(name: String): Int = when (name) {
            "hidden" -> PointerIcon.TYPE_NULL
            "text" -> PointerIcon.TYPE_TEXT
            "vertical-text" -> PointerIcon.TYPE_VERTICAL_TEXT
            "pointer" -> PointerIcon.TYPE_HAND
            "grab" -> PointerIcon.TYPE_GRAB
            "grabbing" -> PointerIcon.TYPE_GRABBING
            "crosshair" -> PointerIcon.TYPE_CROSSHAIR
            "wait", "progress" -> PointerIcon.TYPE_WAIT
            "help" -> PointerIcon.TYPE_HELP
            "context-menu" -> PointerIcon.TYPE_CONTEXT_MENU
            "cell" -> PointerIcon.TYPE_CELL
            "alias" -> PointerIcon.TYPE_ALIAS
            "copy" -> PointerIcon.TYPE_COPY
            "no-drop", "not-allowed" -> PointerIcon.TYPE_NO_DROP
            "move", "all-scroll" -> PointerIcon.TYPE_ALL_SCROLL
            "ew-resize", "e-resize", "w-resize", "col-resize" -> PointerIcon.TYPE_HORIZONTAL_DOUBLE_ARROW
            "ns-resize", "n-resize", "s-resize", "row-resize" -> PointerIcon.TYPE_VERTICAL_DOUBLE_ARROW
            "nesw-resize", "ne-resize", "sw-resize" -> PointerIcon.TYPE_TOP_RIGHT_DIAGONAL_DOUBLE_ARROW
            "nwse-resize", "nw-resize", "se-resize" -> PointerIcon.TYPE_TOP_LEFT_DIAGONAL_DOUBLE_ARROW
            "zoom-in" -> PointerIcon.TYPE_ZOOM_IN
            "zoom-out" -> PointerIcon.TYPE_ZOOM_OUT
            else -> PointerIcon.TYPE_ARROW
        }
    }
}
