package dev.nickolaj.pocketnix.gui

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.AlertDialog
import android.app.Presentation
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.KeyEvent
import android.view.PointerIcon
import android.view.View
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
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
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.graphics.drawable.toDrawable
import androidx.core.view.WindowCompat
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.featureHost
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.core.guestLifecycle
import dev.nickolaj.pocketnix.core.mainActivityIntent
import dev.nickolaj.pocketnix.core.requireFeature
import dev.nickolaj.pocketnix.coreui.ExtraKeysBar
import dev.nickolaj.pocketnix.coreui.MenuAction
import dev.nickolaj.pocketnix.coreui.PocketnixTheme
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
 * One guest toplevel as an Android window: its own document task, so it has
 * its own Recents card and, docked, its own freeform window. The session
 * owns the window; this only shows it while Android keeps the activity.
 *
 * Opened for an app-list entry instead (a launcher tap, a shortcut), it
 * first shows a splash: it boots the VM if needed, launches the app and
 * becomes the window the launch opens.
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

    /** What shows the window on a monitor; null while it shows here. */
    private var presentation: Presentation? = null

    // The client's cursor, for the surface a move to or from a monitor makes.
    private var cursorName = "default"

    private var barTitle by mutableStateOf("")
    private var fullscreen by mutableStateOf(false)

    // A full-screen window's bar, shown over it for a while after a swipe up from the bottom edge.
    private var barRevealed by mutableStateOf(false)
    private var menuOpen = false
    private val hideBar = Runnable { if (!menuOpen) barRevealed = false }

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

    private val feature: GuiFeature get() = requireFeature()
    private val gui: GuiSession get() = feature.session

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        onBackPressedDispatcher.addCallback(this) { minimize() }
        // The window's view is a text editor to Android, which would otherwise show the keyboard on opening it.
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        target = intent.data?.let(::parseApp)
        if (target != null) {
            guard("splash: create") { createLaunch(savedInstanceState) }
            return
        }
        val window = intent.data?.let(::parse)
        // A card from an earlier session, or a window that closed while its notification waited.
        if (window == null || !gui.bind(this, window.first, window.second)) {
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
        // It left a tab for the monitor, or Android made this activity anew.
        gui.monitorOf(id)?.let { m -> guard("window ${id.u}: monitor") { dock(m) } }
    }

    private fun showHere() = newSurface(this).let { show(it, it.root) }

    private fun newSurface(context: Context, remote: WindowSurface.Remote? = null): WindowSurface {
        lateinit var s: WindowSurface
        // A replaced surface is destroyed after its successor is in place, and mustn't take that one's layers along.
        s = WindowSurface(context, gui, this, { bound && surface === s }, remote) { attached ->
            WindowSurface.Flags(
                focused = focused && attached,
                visible = attached && (started || presentation != null),
                maximized = presentation != null || !isInMultiWindowMode,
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
    internal fun dock(m: Monitor) {
        if (!bound) return
        // A monitor in another mode keeps its presentation, as a display takes only one.
        val old = presentation
        val reused = old?.takeIf { it.display.displayId == m.displayId }
        val on = getSystemService(DisplayManager::class.java).getDisplay(m.displayId)
        if (on == null || on.displayId == display?.displayId) return notDocked("The window can't show on this monitor")
        val p = reused ?: presentationOn(on)
        val pad = PadView(this)
        val s = newSurface(p.context, WindowSurface.Remote(pad, m))
        if (reused == null) {
            p.setContentView(s.root)
            try {
                p.show()
            } catch (e: WindowManager.InvalidDisplayException) {
                return refused(p, s, e)
            } catch (e: WindowManager.BadTokenException) {
                return refused(p, s, e)
            }
        }
        surface?.release()
        gui.rehost(this, shown = true)
        presentation = p
        show(s, pad)
        if (reused != null) p.setContentView(s.root)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyFullscreen()
        if (reused == null) old?.dismiss()
    }

    private fun refused(p: Presentation, s: WindowSurface, e: Exception) {
        Log.w(TAG, "window ${windowId.u}: the monitor refused it", e)
        p.dismiss()
        s.release()
        notDocked("The monitor is in use by another app")
    }

    private fun notDocked(why: String) {
        Toast.makeText(this, why, Toast.LENGTH_LONG).show()
        // A monitor it was on before keeps nothing either.
        undock()
        gui.undocked(windowId)
    }

    private fun presentationOn(d: Display) = Presentation(this, d).also { p ->
        p.window?.apply {
            // The focus, and the keyboard with it, stays on the phone when a mouse clicks on the monitor.
            addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            setBackgroundDrawable(android.graphics.Color.BLACK.toDrawable())
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
            WindowCompat.setDecorFitsSystemWindows(this, false)
            // While one animates away its display is still taken, and refuses the next window's.
            setWindowAnimations(0)
        }
        p.setOnDismissListener { guard("window ${windowId.u}: off the monitor") { if (presentation === p) undock() } }
    }

    /** Brings the window back from its monitor; nothing when it's on none. */
    internal fun undock() {
        val p = presentation ?: return
        presentation = null
        surface?.release()
        gui.rehost(this, shown = started)
        showHere()
        p.dismiss()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyFullscreen()
        gui.undocked(windowId)
    }

    /** Takes the window off its monitor without showing it here: this activity is going. */
    private fun dropPresentation() {
        val p = presentation ?: return
        presentation = null
        p.dismiss()
    }

    /** Moved onto its own monitor, as in Android's desktop mode, the activity lost its presentation without hearing of it. */
    private fun undockIfCovered() = guard("window ${windowId.u}: display") {
        if (presentation?.display?.displayId == display?.displayId) undock()
    }

    /**
     * The window, or its trackpad while it's on a monitor, and the bar under
     * it; a full-screen window's bar shows over it only while revealed. While
     * the phone keyboard is up, the extra keys row sits above it in the bar's
     * place.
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
        val covered = fullscreen && !s.onMonitor
        // The fit measures the window as if the keyboard and the row above it weren't there.
        val barPx = if (covered) 0 else with(density) { BAR_HEIGHT.dp.roundToPx() }
        val keyboard = if (typing) max(0, imeBottom - barsBottom) + max(0, typingRowHeight - barPx) else 0
        SideEffect { if (!s.onMonitor) s.keyboardHeight = keyboard }
        LaunchedEffect(typing) { if (!typing) s.ime.keyboardHidden() }
        val bar: @Composable () -> Unit = {
            WindowBar(barTitle, keyboardAction, typingRow, menu = ::menu, onMenu = ::menuOpened)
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
                if (covered && barRevealed && !typing) Box(Modifier.align(Alignment.BottomCenter)) { bar() }
            }
            if (!covered || typing) {
                Box(Modifier.onSizeChanged { if (typing) typingRowHeight = it.height }) { bar() }
            }
        }
    }

    private fun menu(): List<MenuAction> {
        val id = windowId
        val targets = feature.windowTargets()
        val onMonitor = presentation != null
        val extra = buildList {
            if (onMonitor) {
                add(MenuAction(SHOW_ON_PHONE) { undock() })
            } else if (gui.canShowOnMonitor) {
                add(MenuAction(SHOW_ON_MONITOR) { gui.showOnMonitor(id) })
            }
            if (fullscreen) add(MenuAction("Leave full screen") { fullscreen(false) })
            // Only a running shell tab has an id the guest knows.
            add(
                MenuAction(
                    MOVE_TO_TAB,
                    enabled = targets.isNotEmpty(),
                    children = targets.map { t ->
                        val tab = t.agentId
                        MenuAction(t.title) { gui.move(id, tab) }
                    }
                )
            )
        }
        return windowMenu(gui, id, extra, onMonitor)
    }

    private fun menuOpened(open: Boolean) {
        menuOpen = open
        handler.removeCallbacks(hideBar)
        if (!open) handler.postDelayed(hideBar, BAR_REVEAL_MS)
    }

    private fun revealBar() {
        barRevealed = true
        handler.removeCallbacks(hideBar)
        handler.postDelayed(hideBar, BAR_REVEAL_MS)
    }

    // --- A launch's splash ---

    private fun createLaunch(saved: Bundle?) {
        val savedWindow = saved?.getInt(KEY_WINDOW) ?: 0
        val savedLaunch = saved?.getString(KEY_LAUNCH)?.let { gui.launches[it] }
        showSplash()
        when {
            savedWindow != 0 && gui.bindLaunched(this, savedWindow) -> showWindow(savedWindow)

            savedLaunch != null -> follow(savedLaunch)

            // A card whose VM (and so its window or launch) died with the app: Recents restoring it, or a tap
            // on its pin reusing it, which follows as a new intent.
            saved != null || intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0 -> {
                Log.i(TAG, "a stale launch card for ${target?.app}; removing it")
                stale = Runnable { finishAndRemoveTask() }.also { handler.post(it) }
            }

            else -> startLaunch()
        }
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

    /** Boots the VM if it's off, and launches the app; again after a failure. */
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
        val missing = guestLifecycle.startIfReady()
        if (missing.isNotEmpty()) {
            splash?.show(cantStart(guestLifecycle.status.value.boots, missing.map { it.id }))
            return
        }
        follow(gui.launch(t.app, t.action))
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
                    is LaunchState.Opened -> bindTo(ls.window)
                    is LaunchState.Activated -> bindTo(ls.window)
                    else -> splash?.show(status)
                }
            }
        }
    }

    /** A pinned app of a guest whose apps start inside its desktop: there's nothing to launch, so the desktop opens. */
    private fun desktopInstead(desktop: GuiBackend) {
        desktop.open()
        startActivity(mainActivityIntent().addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        cancelLaunch()
    }

    /** The launch ended with [window]: show it here, or bring forward the task already showing it. */
    private fun bindTo(window: Int) {
        if (bound) return
        if (gui.bindLaunched(this, window)) {
            showWindow(window)
        } else {
            gui.raise(window)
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
                startLaunch()
            } else if (launch?.state?.value is LaunchState.Failed) {
                startLaunch()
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
        surface?.pushState()
    }

    override fun onResume() {
        super.onResume()
        undockIfCovered()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        undockIfCovered()
    }

    override fun onStop() {
        started = false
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
        handler.removeCallbacks(hideBar)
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
        dropPresentation()
        super.onDestroy()
    }

    /** The guest unmapped the window, or it moved to a tab: the task goes without the client hearing of it. */
    override fun dismiss() {
        closedByGuest = true
        dropPresentation()
        finishAndRemoveTask()
    }

    /** To the back, except from a monitor: there the request isn't about this screen, and a Back gesture is a trackpad's slip. */
    override fun minimize() {
        if (presentation == null) moveTaskToBack(true)
    }

    /** Full screen hides the system bars and the window's own, until a swipe up from the bottom edge; on a monitor only the client changes. */
    override fun fullscreen(on: Boolean) {
        if (!bound || fullscreen == on) return
        fullscreen = on
        gui.fullscreenChanged(windowId, on)
        barRevealed = false
        applyFullscreen()
        surface?.pushState()
    }

    private fun applyFullscreen() {
        val on = fullscreen && presentation == null
        window.insetsController?.let {
            val bars = android.view.WindowInsets.Type.systemBars()
            if (on) {
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                it.hide(bars)
            } else {
                it.show(bars)
            }
        }
        surface?.onEdgeSwipe = if (on) ::revealBar else null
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

    /** An app-list entry to launch, and the action ("" for none). */
    internal data class AppTarget(val app: String, val action: String, val guest: String = GuestRecord.LOCAL_ID)

    companion object {
        internal const val SCHEME = "pocketnix-gui"
        private const val TAG = "GuiWindowActivity"
        private const val KEY_WINDOW = "window"
        private const val KEY_LAUNCH = "launch"
        private const val GUEST_PARAM = "guest"
        private const val BAR_REVEAL_MS = 4_000L

        /**
         * Launches entry [app] ([action] "" for none) on a splash that becomes
         * its window. The same entry and action share a task, so a second tap
         * brings the first forward the way an Android app's icon does;
         * [newWindow] always starts another. It's guest [guest]'s app; the
         * local guest's URI names none, as it did before guest records.
         */
        fun appIntent(context: Context, app: String, action: String = "", newWindow: Boolean = false, guest: String = GuestRecord.LOCAL_ID): Intent {
            val uri = Uri.Builder().scheme(SCHEME).authority("app").appendPath(app)
                .apply { if (action.isNotEmpty()) appendQueryParameter("action", action) }
                .apply { if (newWindow) appendQueryParameter("new", UUID.randomUUID().toString()) }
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
            return AppTarget(app, query("action").orEmpty(), query(GUEST_PARAM) ?: GuestRecord.LOCAL_ID)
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
