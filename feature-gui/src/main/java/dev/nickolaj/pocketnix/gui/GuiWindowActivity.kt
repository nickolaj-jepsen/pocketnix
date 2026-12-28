package dev.nickolaj.pocketnix.gui

import android.annotation.SuppressLint
import android.app.ActivityManager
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
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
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
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.KeysBeforeIme
import dev.nickolaj.pocketnix.core.featureHost
import dev.nickolaj.pocketnix.core.featureOf
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.core.guestLifecycle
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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** What a launch asks of the active guest. */
internal sealed interface LaunchGuest {
    data object Active : LaunchGuest

    /** The app is [to]'s, which isn't active. */
    data class Other(val to: GuestRecord) : LaunchGuest

    /** The app's guest was removed. */
    data object Gone : LaunchGuest
}

/**
 * A guest window popped out of the strip: its own document task, so it has
 * its own Recents card and, in Android's desktop mode, its own freeform
 * window. The session owns the window; this only shows it while Android keeps
 * the activity.
 *
 * Opened for an app instead (a home-screen shortcut, `ControlActivity`), it
 * first shows a splash: it boots the VM if needed, launches the app and
 * gives way to the window the launch opens in the strip, or to the app's newest
 * if it has one. A popped-out window without an activity it shows itself.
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

    // A launch's splash until it's bound to the window, and then the window's title.
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, e -> Log.e(TAG, "following the app failed", e) }
    )
    private var target: AppTarget? = null
    private var splashHost: WindowSplashHost? = null
    private var boundGuestId: String = GuestRecord.LOCAL_ID

    private val feature: GuiFeature get() = featureHost.featureOf<GuiFeature>(boundGuestId) ?: requireFeature()
    private val gui: GuiSession get() = feature.session

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        onBackPressedDispatcher.addCallback(this) {
            when {
                surface?.input?.mouseBack?.hadBack() == true -> {}
                fullscreen -> fullscreen(false)
                else -> minimize()
            }
        }
        // The window's view is a text editor to Android, which would otherwise show the keyboard on opening it.
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        target = intent.data?.let(::parseApp)
        target?.let { t ->
            boundGuestId = t.guest
            guard("splash: create") {
                splashHost = WindowSplashHost(this, t, { feature }, scope, handler, { bound }, { started }, ::iconBitmap, ::showWindow).also {
                    it.create(savedInstanceState, intent.flags)
                }
            }
            return
        }
        val window = intent.data?.let(::parseWindow)
        if (window != null) boundGuestId = window.guest
        // A card from an earlier session, or a window that closed while its notification waited.
        if (window == null || !gui.bind(this, taskId, window.instance, window.id)) {
            finishAndRemoveTask()
            return
        }
        showWindow(window.id)
    }

    /** Shows bound window [id] in place of anything this showed before. */
    private fun showWindow(id: Int) {
        windowId = id
        bound = true
        splashHost?.clearSplash()
        val s = WindowSurface(this, gui, this, { bound }) { attached ->
            WindowSurface.Flags(
                focused = focused && attached,
                visible = attached && started,
                maximized = !isInMultiWindowMode,
                fullscreen = fullscreen
            )
        }
        surface = s
        keyboardAction = s.ime::toggleKeyboard
        setContent { PocketnixTheme { WindowContent(s) } }
        scope.launch { guestLifecycle.hostNames.collect { guard("window ${id.u}: title") { toplevelChanged() } } }
        // The activity started before its window existed.
        if (started) s.pushState()
        if (focused) s.input.focused()
        if (gui.fullscreen(id)) fullscreen(true)
    }

    /**
     * The window and the bar under it; a full-screen window's bar shows over
     * it only while revealed, but for a screen reader. While the phone
     * keyboard is up, the extra keys row sits above it in the bar's place.
     */
    @Composable
    private fun WindowContent(s: WindowSurface) {
        val density = LocalDensity.current
        val config by featureHost.control.config.collectAsState()
        val imeBottom = WindowInsets.ime.getBottom(density)
        val insets = WindowInsets.systemBars.union(WindowInsets.displayCutout)
        val barsBottom = insets.getBottom(density)
        val typing = imeBottom > 0
        var typingRowHeight by remember { mutableIntStateOf(0) }
        val typingRow: (@Composable () -> Unit)? = if (typing) {
            {
                val colors = MaterialTheme.colorScheme
                CompositionLocalProvider(LocalContentColor provides colors.onSurface) {
                    ExtraKeysBar(
                        rows = extraKeyRows(config),
                        modifiers = s.ime.modifiers,
                        onKey = s.ime::extraKey,
                        onKeyboard = s.ime::toggleKeyboard,
                        background = colors.surfaceContainer
                    )
                }
            }
        } else {
            null
        }
        val covered = fullscreen && !exploring
        // The fit measures the window as if the keyboard and the row above it weren't there.
        val barPx = if (covered) 0 else with(density) { BAR_HEIGHT.dp.roundToPx() }
        val keyboard = if (typing) max(0, imeBottom - barsBottom) + max(0, typingRowHeight - barPx) else 0
        SideEffect { s.keyboardHeight = keyboard }
        LaunchedEffect(typing) { if (!typing) s.ime.keyboardHidden() }
        val bar: @Composable () -> Unit = {
            WindowBar(barTitle, keyboardAction, typingRow, menu = ::menu, onLeaveFullscreen = if (fullscreen) ({ fullscreen(false) }) else null)
        }
        // Edge to edge is enforced: keep the guest's window out from under the bars, cutout, caption and keyboard.
        Column(
            Modifier
                .fillMaxSize()
                .background(Color.Black)
                .windowInsetsPadding(insets.union(WindowInsets.ime))
        ) {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                AndroidView(factory = { KeysFirst(it).apply { addView(s.root) } }, modifier = Modifier.fillMaxSize())
                if (covered && barRevealed && !typing) RevealedBar(Modifier.align(Alignment.BottomCenter), bar)
            }
            if (!covered || typing) {
                Box(Modifier.onSizeChanged { if (typing) typingRowHeight = it.height }) { bar() }
            }
        }
    }

    /** Around the window's view, whose keys these are: sees them before Android's input method. */
    private class KeysFirst(context: Context) : FrameLayout(context) {
        private val beforeIme = KeysBeforeIme()

        override fun dispatchKeyEventPreIme(event: KeyEvent): Boolean {
            if (!guard("popped-out window: key before the input method", false) { beforeIme.takes(event, may = true) }) return super.dispatchKeyEventPreIme(event)
            // From the top, the way of the keys that come out of the input method.
            rootView.dispatchKeyEvent(event)
            return true
        }
    }

    /** A full-screen window's [bar], over Android's own that came with the same swipe. */
    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun RevealedBar(modifier: Modifier, bar: @Composable () -> Unit) {
        val under = WindowInsets.navigationBarsIgnoringVisibility
        // It takes the touches, which would go to the window and hide it.
        Box(modifier.background(MaterialTheme.colorScheme.surfaceContainer).pointerInput(Unit) {}.windowInsetsPadding(under)) { bar() }
    }

    private fun menu(): List<MenuAction> {
        val id = windowId
        // On a splash, which leads to the window: it opens in the strip, where nobody is looking.
        val newWindow = gui.appOf(id)?.let { app -> { startActivity(appIntent(this, app.id, newWindow = true, guest = boundGuestId)) } }
        return windowMenu(gui, id, newWindow, moveBack = { gui.popIn(id) })
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        splashHost?.onNewIntent()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (bound && target != null) outState.putInt(KEY_WINDOW, windowId)
        splashHost?.onSaveInstanceState(outState)
    }

    private fun iconBitmap(app: AppEntry): Bitmap? = gui.catalog.icon(app.icon, gui.iconSize(large = true))?.let { BitmapFactory.decodeFile(it.path) }

    override fun onStart() {
        super.onStart()
        started = true
        touchExploration.start()
        surface?.pushState()
        splashHost?.onStart()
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
        splashHost?.onDestroy(isFinishing)
        if (bound) {
            surface?.release()
            // Finishing without the guest asking: the user closed it (caption X, a Recents swipe).
            gui.unbind(this, userClosed = isFinishing && !closedByGuest && !isChangingConfigurations)
        }
        super.onDestroy()
    }

    /** The guest unmapped the window, or it moved to the strip: the task goes without the client hearing of it. */
    override fun dismiss() {
        closedByGuest = true
        finishAndRemoveTask()
    }

    override fun minimize() {
        moveTaskToBack(true)
    }

    /** Full screen hides the system bars and the window's own, until a swipe up from the bottom edge or Back. */
    override fun fullscreen(on: Boolean) {
        if (!bound || fullscreen == on) return
        fullscreen = on
        gui.fullscreenChanged(windowId, on)
        barRevealed = false
        applyFullscreen()
        surface?.pushState()
    }

    private fun applyFullscreen() {
        window.insetsController?.let {
            val bars = android.view.WindowInsets.Type.systemBars()
            if (fullscreen) {
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                it.hide(bars)
            } else {
                it.show(bars)
            }
        }
        surface?.hiddenBar = hiddenBar.takeIf { fullscreen && !exploring }
    }

    override fun toplevelChanged() {
        if (!bound) return
        val t = windowTitle(gui.title(windowId), guestLifecycle.hostNames.value[boundGuestId])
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
        surface?.view?.pointerIcon = PointerIcon.getSystemIcon(this, pointerType(name))
        surface?.cursor(name)
    }

    /** An app-list entry to launch, and the action ("" for none). [newWindow]: though the app has one open. */
    internal data class AppTarget(val app: String, val action: String, val guest: String = GuestRecord.LOCAL_ID, val newWindow: Boolean = false)

    /** A popped-out window's compositor instance, toplevel id, and owning guest id. */
    internal data class WindowTarget(val instance: String, val id: Int, val guest: String = GuestRecord.LOCAL_ID)

    companion object {
        internal const val SCHEME = "pocketnix-gui"
        private const val TAG = "GuiWindowActivity"
        private const val KEY_WINDOW = "window"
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

        /** What the bar and Recents call a window: the strip isn't there to tell whose it is. [host] is null while that needs no telling. */
        internal fun windowTitle(title: String, host: String?): String = if (host == null) title else "$title · $host"

        /** What [wanted], a launch's guest, asks of an app on [active] among [guests]. */
        internal fun launchGuest(wanted: String, active: GuestRecord, guests: List<GuestRecord>): LaunchGuest = when {
            wanted == active.id -> LaunchGuest.Active
            else -> guests.firstOrNull { it.id == wanted }?.let { LaunchGuest.Other(it) } ?: LaunchGuest.Gone
        }

        /** Whether a task's base intent is a launch's, which shows its window under the app's URI. */
        internal fun isLaunchTask(t: ActivityManager.AppTask): Boolean = runCatching { t.taskInfo.baseIntent.data?.let(::parseApp) != null }.getOrDefault(false)

        /** Opens (or brings back) the task of toplevel [id]: one document per window, deduplicated by its URI. */
        fun intent(context: Context, instance: String, id: Int, guest: String = GuestRecord.LOCAL_ID): Intent = Intent(context, GuiWindowActivity::class.java)
            .setData(windowUri(instance, id, guest))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NEW_DOCUMENT)

        /** A window URI's compositor instance and toplevel id. */
        fun parse(uri: Uri): Pair<String, Int>? = parseWindow(uri)?.let { it.instance to it.id }

        /** A window URI's compositor instance, toplevel id, and owning guest id. */
        internal fun parseWindow(uri: Uri): WindowTarget? = windowTarget(uri.scheme, uri.host, uri.pathSegments, uri::getQueryParameter)

        internal fun windowTarget(scheme: String?, host: String?, path: List<String>, query: (String) -> String?): WindowTarget? {
            if (scheme != SCHEME || host != "window") return null
            if (path.size != 2) return null
            val id = path[1].toLongOrNull()?.takeIf { it in 1..0xffffffffL } ?: return null
            return WindowTarget(path[0], id.toInt(), query(GUEST_PARAM) ?: GuestRecord.LOCAL_ID)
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
