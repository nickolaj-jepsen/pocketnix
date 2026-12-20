package dev.nickolaj.pocketnix.gui

import android.app.Presentation
import android.content.Context
import android.hardware.display.DisplayManager
import android.util.Log
import android.view.Display
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.core.graphics.drawable.toDrawable
import androidx.core.view.WindowCompat
import dev.nickolaj.pocketnix.core.guard

/**
 * Manages a [GuiWindowActivity]'s [Presentation] on an external monitor:
 * docking, reusing across mode changes, refusing unavailable displays,
 * returning the window to the phone, and tearing down on exit.
 */
internal class WindowPresentationHost(
    private val activity: GuiWindowActivity,
    private val gui: () -> GuiSession,
    private val isBound: () -> Boolean,
    private val isStarted: () -> Boolean,
    private val currentSurface: () -> WindowSurface?,
    private val newRemoteSurface: (Context, WindowSurface.Remote) -> WindowSurface,
    private val show: (WindowSurface, View) -> Unit,
    private val showHere: () -> Unit,
    private val applyFullscreen: () -> Unit
) {
    /** What shows the window on a monitor; null while it shows here. */
    private var presentation: Presentation? = null

    /** Whether the window currently shows on an external monitor. */
    val docked: Boolean get() = presentation != null

    /** Shows the window on [m], and its trackpad on the phone; on a monitor that can't take it, says so and leaves it here. */
    fun dock(m: Monitor) {
        if (!isBound()) return
        // A monitor in another mode keeps its presentation, as a display takes only one.
        val old = presentation
        val reused = old?.takeIf { it.display.displayId == m.displayId }
        val on = activity.getSystemService(DisplayManager::class.java).getDisplay(m.displayId)
        if (on == null || on.displayId == activity.display?.displayId) return notDocked("The window can't show on this monitor")
        val p = reused ?: presentationOn(on)
        val pad = PadView(activity)
        val s = newRemoteSurface(p.context, WindowSurface.Remote(pad, m))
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
        currentSurface()?.release()
        gui().rehost(activity, shown = true)
        presentation = p
        show(s, pad)
        if (reused != null) p.setContentView(s.root)
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyFullscreen()
        if (reused == null) old?.dismiss()
    }

    /** Brings the window back from its monitor; nothing when it's on none. */
    fun undock() {
        val p = presentation ?: return
        presentation = null
        currentSurface()?.release()
        gui().rehost(activity, shown = isStarted())
        showHere()
        p.dismiss()
        activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyFullscreen()
        gui().undocked(activity.windowId)
    }

    /** Takes the window off its monitor without showing it here: this activity is going. */
    fun drop() {
        val p = presentation ?: return
        presentation = null
        p.dismiss()
    }

    /** Moved onto its own monitor, as in Android's desktop mode, the activity lost its presentation without hearing of it. */
    fun undockIfCovered() = guard("window ${activity.windowId.u}: display") {
        if (presentation?.display?.displayId == activity.display?.displayId) undock()
    }

    private fun refused(p: Presentation, s: WindowSurface, e: Exception) {
        Log.w(TAG, "window ${activity.windowId.u}: the monitor refused it", e)
        p.dismiss()
        s.release()
        notDocked("The monitor is in use by another app")
    }

    private fun notDocked(why: String) {
        Toast.makeText(activity, why, Toast.LENGTH_LONG).show()
        // A monitor it was on before keeps nothing either.
        undock()
        gui().undocked(activity.windowId)
    }

    private fun presentationOn(d: Display) = Presentation(activity, d).also { p ->
        p.window?.apply {
            // The focus, and the keyboard with it, stays on the phone when a mouse clicks on the monitor.
            addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            setBackgroundDrawable(android.graphics.Color.BLACK.toDrawable())
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
            WindowCompat.setDecorFitsSystemWindows(this, false)
            // While one animates away its display is still taken, and refuses the next window's.
            setWindowAnimations(0)
        }
        p.setOnDismissListener { guard("window ${activity.windowId.u}: off the monitor") { if (presentation === p) undock() } }
    }

    private companion object {
        const val TAG = "WindowPresentationHost"
    }
}
