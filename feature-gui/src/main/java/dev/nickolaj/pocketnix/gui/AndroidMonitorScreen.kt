package dev.nickolaj.pocketnix.gui

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.app.Presentation
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Insets
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.util.Log
import android.view.Display
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inspector.WindowInspector
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.content.edit
import androidx.core.graphics.drawable.toDrawable
import androidx.core.view.WindowCompat
import dev.nickolaj.pocketnix.core.AppForeground
import dev.nickolaj.pocketnix.core.MAIN_ACTIVITY
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.core.requireFeature
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * A [Presentation] on the monitor, which stays up as one window takes
 * another's place: a display takes only one, and for a moment after one is
 * dismissed Android refuses the next. It's the application's, so it outlives
 * the shell's activity, but not its task ([ShellTask]).
 */
internal class AndroidMonitorScreen(private val app: Context, private val session: GuiSession) : MonitorScreen {
    override var onLost: () -> Unit = {}
    private val shell = ShellTask(app, ::lost)
    override val shellOn: StateFlow<Int> get() = shell.display
    private val timer = MainTimer("the monitor's bars")
    private var current: Screen? = null

    private val prefs by lazy { app.getSharedPreferences("gui-monitor", Context.MODE_PRIVATE) }

    override var bars: Boolean
        get() = prefs.getBoolean(BARS, false)
        set(v) {
            prefs.edit { putBoolean(BARS, v) }
            applyBars()
        }

    override fun show(id: Int, m: Monitor): DockedWindow? {
        // Android has dismissed the one of a monitor that was pulled, and says so only later.
        val s = current?.takeIf { it.display.displayId == m.displayId && it.isShowing } ?: open(m) ?: return null
        return MonitorWindow(app, s.context, session, this, id, m).also(s::put)
    }

    private fun open(m: Monitor): Screen? {
        val display = app.getSystemService(DisplayManager::class.java)?.getDisplay(m.displayId) ?: return null
        if (!shell.exists) return null
        // Android gives the presentation to our task with the focus, and may refuse it when none has that.
        if (AppForeground.process.visible.value) shell.takeFocus()
        val s = Screen(display)
        try {
            s.show()
        } catch (e: WindowManager.InvalidDisplayException) {
            return refused(s, e)
        } catch (e: WindowManager.BadTokenException) {
            return refused(s, e)
        }
        current?.let(::close)
        current = s
        shell.hosts(m.displayId)
        return s
    }

    private fun refused(s: Screen, e: Exception): Screen? {
        Log.w(TAG, "display ${s.display.displayId}: refused", e)
        s.abandon()
        return null
    }

    /** Takes [w] off the monitor; nothing when another window is there. */
    fun remove(w: MonitorWindow) {
        current?.takeIf { it.shown === w }?.let(::close)
    }

    private fun close(s: Screen) {
        // Without the window the monitor's launcher would get them.
        if (s.hasKeys && AppForeground.process.visible.value) shell.takeFocus()
        current = null
        shell.hosts(null)
        s.dismiss()
    }

    private fun lost() {
        val s = current ?: return
        current = null
        shell.hosts(null)
        s.dismiss()
        onLost()
    }

    fun applyBars() {
        current?.applyBars()
    }

    override fun refused(shellThere: Boolean) {
        val text = if (shellThere) "pocketnix is on the monitor itself. Move it back to the phone to show a window there." else "The monitor isn't taking windows right now. Try again in a moment."
        Toast.makeText(app, text, Toast.LENGTH_LONG).show()
    }

    override fun toPhone() = shell.takeFocus()

    override fun close() {
        current?.let(::close)
        shell.close()
        timer.cancelAll()
    }

    private inner class Screen(d: Display) : Presentation(app, d) {
        var shown: MonitorWindow? = null
            private set

        private val frame = FrameLayout(context).apply { setBackgroundColor(Color.BLACK) }

        // The first insets have bars that hide a moment later, and a taskbar's change in steps.
        private val room = Settled(Insets.NONE, BARS_SETTLE_MS, timer) { frame.setPadding(it.left, it.top, it.right, it.bottom) }

        /** Whether hardware keys come here. */
        val hasKeys: Boolean get() = window?.decorView?.hasWindowFocus() == true

        init {
            // Escape and Back are Dialog's cue to go.
            setCancelable(false)
            window?.apply {
                // Focusable, so that a click brings the keys here and the bars are ours to hide; the phone's keyboard stays the phone's.
                addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                setBackgroundDrawable(Color.BLACK.toDrawable())
                setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
                WindowCompat.setDecorFitsSystemWindows(this, false)
                // While one animates away its display is still taken, and refuses the next one.
                setWindowAnimations(0)
            }
            setContentView(frame)
            frame.setOnApplyWindowInsetsListener { _, i ->
                room.told(i.getInsets(WindowInsets.Type.systemBars()))
                WindowInsets.CONSUMED
            }
            setOnDismissListener { guard("the monitor's screen: dismissed") { if (current === this) lost() } }
        }

        /** Shows [w] in place of what's here. */
        fun put(w: MonitorWindow) {
            shown = w
            frame.removeAllViews()
            frame.addView(w.surface.root)
            // With no view focused, the first arrow key would only leave touch mode.
            w.surface.view.post { w.surface.view.requestFocus() }
            applyBars()
            w.monitorFocus(hasKeys)
        }

        /** To be called once it shows, as Android hides the bars itself then. */
        fun applyBars() {
            val c = window?.insetsController ?: return
            c.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (bars && shown?.fullscreen != true) c.show(WindowInsets.Type.systemBars()) else c.hide(WindowInsets.Type.systemBars())
        }

        /** Lets go of one that never showed, which [dismiss] does nothing for. */
        fun abandon() = onStop()

        override fun dispatchKeyEvent(event: KeyEvent): Boolean = guard("the monitor's screen: key", false) { shown?.key(event) == true } || super.dispatchKeyEvent(event)

        // Back on the monitor is nobody's.
        @Deprecated("Deprecated in Java")
        override fun onBackPressed() {
        }

        override fun onWindowFocusChanged(hasFocus: Boolean) = guard("the monitor's screen: focus") {
            super.onWindowFocusChanged(hasFocus)
            if (hasFocus) app.requireFeature<GuiFeature>().windowFocused { app.getSystemService(ClipboardManager::class.java)?.primaryClip?.takeIf { it.itemCount > 0 } }
            shown?.monitorFocus(hasFocus)
        }
    }

    private companion object {
        const val TAG = "AndroidMonitorScreen"
        const val BARS = "bars"

        // Longer than the bars take to hide as the screen comes up, and shorter than a window's own wait for its size to settle.
        const val BARS_SETTLE_MS = 100L
    }
}

/**
 * Whether one of the app's [windows] with the keys is that of [decor], or one over it such as a menu. Another task's doesn't
 * count: Android would give a presentation to that task, and end it along with that.
 */
internal fun hasKeys(decor: View, windows: List<View>): Boolean = windows.any { it.hasWindowFocus() && it.applicationWindowToken == decor.windowToken }

/**
 * The shell's task, which Android gives a presentation of ours to. Its end,
 * or a move to the monitor, takes the presentation away without a word, so
 * this watches for both and calls [lost]. Main thread only.
 */
private class ShellTask(private val app: Context, private val lost: () -> Unit) : Application.ActivityLifecycleCallbacks {
    private val application = app.applicationContext as? Application
    private var activity: Activity? = null

    private val _display = MutableStateFlow(Display.DEFAULT_DISPLAY)

    /** The display the activity was last seen on: after a move to a monitor and back Android can keep naming the monitor. */
    val display: StateFlow<Int> = _display.asStateFlow()

    // The task that has the presentation, and the monitor it's on.
    private var host: Int? = null
    private var monitor: Int? = null

    init {
        application?.registerActivityLifecycleCallbacks(this)
    }

    /** A presentation shows on display [on] by now, or none does. */
    fun hosts(on: Int?) {
        monitor = on
        host = activity?.taskId.takeIf { on != null }
    }

    val exists: Boolean get() = activity != null

    /** Brings the task to the front on the phone, and the keys with it, unless they're there. */
    fun takeFocus() {
        val a = activity ?: return
        // A move to the front while its menu has the keys can lose them to the monitor's launcher.
        if (hasKeys(a.window.decorView, WindowInspector.getGlobalWindowViews())) return
        app.getSystemService(ActivityManager::class.java).appTasks.firstOrNull { t -> runCatching { t.taskInfo.taskId }.getOrNull() == a.taskId }?.moveToFront()
    }

    fun close() {
        application?.unregisterActivityLifecycleCallbacks(this)
    }

    private fun saw(a: Activity) = guard("the shell's task") {
        if (a.javaClass.name != MAIN_ACTIVITY) return@guard
        if (a !== activity) {
            activity = a
            // A move to another display is a configuration change, which the activity outlives.
            (a as? ComponentActivity)?.addOnConfigurationChangedListener { guard("the shell's display") { if (a === activity) placed(a) } }
        }
        placed(a)
    }

    private fun placed(a: Activity) {
        val now = a.display?.displayId ?: return
        val moved = now != _display.value
        _display.value = now
        val task = host ?: return
        if (a.taskId != task || (moved && now == monitor)) lost()
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = saw(activity)

    // The first of these may be before this was registered.
    override fun onActivityStarted(activity: Activity) = saw(activity)

    override fun onActivityResumed(activity: Activity) = saw(activity)

    override fun onActivityDestroyed(activity: Activity) = guard("the shell's end") {
        if (activity !== this.activity) return@guard
        this.activity = null
        if (activity.isFinishing && host != null) lost()
    }

    override fun onActivityPaused(activity: Activity) {}
    override fun onActivityStopped(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
}
