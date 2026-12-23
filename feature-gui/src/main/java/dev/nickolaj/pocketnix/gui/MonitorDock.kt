package dev.nickolaj.pocketnix.gui

import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display
import dev.nickolaj.pocketnix.core.guard
import kotlin.math.roundToInt

/**
 * Tracks the window docked on an external monitor and builds the `output`
 * message for the compositor. Locks keep the existing order: [outputLock]
 * is always taken before [lock].
 */
internal class MonitorDock(
    private val app: Context,
    private val monitors: Monitors,
    private val lock: Any,
    /** Whether a window shows in the main screen, in no task of its own; null when it's gone. Called under [lock]. */
    private val inApp: (Int) -> Boolean?,
    private val isConnected: () -> Boolean,
    /** Whether [moveOutOfTab] has any effect now. */
    private val canMoveOut: () -> Boolean,
    private val send: (ByteArray) -> Unit,
    private val moveOutOfTab: (Int) -> Unit,
    private val activityOf: (Int) -> GuiWindowActivity?
) {
    private class Docked(val window: Int, val monitor: Monitor)

    // The window shown on a monitor, under [lock]: windows close on the link's thread.
    private var docked: Docked? = null

    // Held from reading [docked] to queueing its `output`, so the last one queued is the last state's. Taken before [lock].
    private val outputLock = Any()

    /** The display's frame interval as `output` last read it, in nanoseconds. */
    @Volatile var frameNs: Long = 0L
        private set

    /**
     * Shows window [id] on the first monitor, and returns the one there to
     * the phone. A window in the main screen leaves it first, and takes the
     * monitor as its activity binds.
     */
    fun showOnMonitor(id: Int) = guard("window ${id.u}: show on a monitor") {
        val m = monitors.first() ?: return@guard
        val tabbed: Boolean
        val before = synchronized(lock) {
            tabbed = inApp(id) ?: return@guard
            if (tabbed && !canMoveOut()) return@guard
            docked.also { docked = Docked(id, m) }
        }
        // A display takes one window: the old one leaves before the new one comes.
        if (before != null && before.window != id) activityOf(before.window)?.undock()
        sendOutput()
        if (tabbed) moveOutOfTab(id) else activityOf(id)?.dock(m)
    }

    /** The monitor window [id] belongs on, for an activity that binds it; null for the phone. */
    fun monitorOf(id: Int): Monitor? = synchronized(lock) { docked?.takeIf { it.window == id }?.monitor }

    /** Window [id] isn't on a monitor any more; nothing when it wasn't. */
    fun undocked(id: Int) {
        synchronized(lock) {
            if (docked?.window != id) return
            docked = null
        }
        sendOutput()
    }

    /** Under [lock]: drops a docked window still in the main screen or missing after a hello. */
    fun pruneAfterHello() {
        docked = docked?.takeIf { inApp(it.window) == false }
    }

    fun monitorGone(displayId: Int) {
        val id = synchronized(lock) { docked?.takeIf { it.monitor.displayId == displayId }?.window } ?: return
        undocked(id)
        activityOf(id)?.undock()
    }

    fun monitorChanged(displayId: Int) {
        val d = synchronized(lock) { docked?.takeIf { it.monitor.displayId == displayId } } ?: return
        val now = monitors.of(displayId) ?: return monitorGone(displayId)
        if (now == d.monitor) return
        synchronized(lock) {
            if (docked !== d) return
            docked = Docked(d.window, now)
        }
        sendOutput()
        // A new refresh rate alone is the compositor's to know.
        if (now.copy(refresh = d.monitor.refresh) != d.monitor) activityOf(d.window)?.dock(now)
    }

    fun sendOutput() = synchronized(outputLock) {
        if (isConnected()) send(output())
    }

    /** The display a new window opens on, or the monitor while a window shows on one. */
    private fun output(): ByteArray {
        synchronized(lock) { docked?.monitor }?.let { m ->
            frameNs = frameInterval(m.refresh)
            return Gui.output(m.width, m.height, m.scale, m.refresh)
        }
        val dm = app.resources.displayMetrics
        val display = app.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
        val refresh = ((display?.refreshRate ?: 60f) * 1000).roundToInt()
        frameNs = frameInterval(refresh)
        return Gui.output(dm.widthPixels, dm.heightPixels, dm.densityDpi / 160f, refresh)
    }

    /** Nanoseconds a frame at [refresh] mHz; a display that reports none counts as 60 Hz. */
    private fun frameInterval(refresh: Int) = 1_000_000_000_000L / (refresh.takeIf { it > 0 } ?: 60_000)
}
