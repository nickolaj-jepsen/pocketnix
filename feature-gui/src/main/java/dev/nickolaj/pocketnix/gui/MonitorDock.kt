package dev.nickolaj.pocketnix.gui

import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display
import dev.nickolaj.pocketnix.core.guard
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The window docked on an external monitor, of which there's at most one, and
 * the `output` message that tells the compositor of the display. A docked
 * window stays in the strip, where its page is the trackpad. Main thread only,
 * but for [undocked], [sendOutput] and what's read under [lock]; [outputLock]
 * is always taken before [lock].
 */
internal class MonitorDock(
    private val app: Context,
    private val monitors: Monitors,
    private val screen: MonitorScreen,
    private val timer: Timer,
    private val lock: Any,
    /** Whether an open window shows in the strip, in no task of its own; null when it's gone. Called under [lock]. */
    private val inApp: (Int) -> Boolean?,
    private val isConnected: () -> Boolean,
    private val send: (ByteArray) -> Unit,
    /** Tells who lists the windows that one was docked or undocked. Called under [lock]. */
    private val publish: () -> Unit,
    private val popIn: (Int) -> Unit,
    /** Whether pocketnix is in sight. */
    private val visible: () -> Boolean,
    /** Makes a docked window its window's host, in place of a page. */
    private val bind: (DockedWindow) -> Unit,
    private val unbind: (WindowHost) -> Unit,
    private val onMain: (String, () -> Unit) -> Unit
) {
    private class Docked(val window: DockedWindow, val monitor: Monitor, val number: Int) {
        val id get() = window.windowId
    }

    // The window shown on a monitor, under [lock]: windows close on the link's thread.
    private var docked: Docked? = null

    // Counts the dockings, under [lock]: each has a trackpad of its own.
    private var dockings = 0

    // The window that waits for Android to take it, how often it will be asked again, and the monitor it goes back to by itself; null when the person asked.
    @Volatile private var wanted = 0
    private var tries = 0
    private var back: Monitor? = null
    private val retry = Runnable { attempt() }

    /** Window [id] was on [monitor] as that went. */
    private class Left(val id: Int, val monitor: Monitor)

    // Under [lock], as [docked] is.
    private var left: Left? = null
    private val forget = Runnable { synchronized(lock) { left = null } }

    // Held from reading [docked] to queueing its `output`, so the last one queued is the last state's. Taken before [lock].
    private val outputLock = Any()

    private val _attached = MutableStateFlow(monitors.first())

    /** The monitor a window would show on; null with none attached. */
    val attached: StateFlow<Monitor?> = _attached.asStateFlow()

    // The person wants nothing on the monitor that's attached.
    private var declined = false
    private var waiting = false
    private val _offers = MutableStateFlow(true)

    /** Whether to offer the person a monitor that's attached: not once they've declined it, nor while a window is on its way there. */
    val offers: StateFlow<Boolean> = _offers.asStateFlow()

    /** The display's frame interval as `output` last read it, in nanoseconds. */
    @Volatile var frameNs: Long = 0L
        private set

    init {
        screen.onLost = { synchronized(lock) { docked?.id }?.let(::undocked) }
    }

    /**
     * Shows window [id] on the first monitor, in place of the one there. One in
     * a task of its own moves into the shell first, as what a task shows on a
     * monitor ends with the task. Android may refuse for a moment, so this asks
     * a few times, and says so when it gives up.
     */
    fun showOnMonitor(id: Int) = guard("window ${id.u}: show on a monitor") {
        // On it already, or there's none.
        if (monitors.first()?.displayId == monitorOf(id)?.displayId) return@guard
        val inStrip = synchronized(lock) { inApp(id) } ?: return@guard
        if (!inStrip) popIn(id)
        synchronized(lock) { left = null }
        ask(id, back = null)
    }

    private fun ask(id: Int, back: Monitor?) {
        wanted = id
        tries = TRIES
        this.back = back
        attempt()
    }

    private fun attempt() {
        timer.cancel(retry)
        val m = monitors.first()
        val id = wanted
        // It may have closed or popped out since.
        val refused = m != null && synchronized(lock) { inApp(id) } == true && !dock(id, m)
        waiting = refused && --tries > 0
        offer()
        if (waiting) {
            timer.schedule(RETRY_MS, retry)
        } else if (refused && back == null) {
            screen.refused(shellThere = screen.shellOn.value == m?.displayId)
        }
    }

    private fun offer() {
        _offers.value = !declined && !waiting
    }

    /** The person wants no window on the monitor, until one is plugged in again. */
    fun decline() {
        declined = true
        offer()
    }

    /** Puts window [id] on [m]; false when Android refuses it. */
    private fun dock(id: Int, m: Monitor): Boolean {
        val w = screen.show(id, m) ?: return false
        var before: Docked? = null
        val open = synchronized(lock) {
            (inApp(id) == true).also {
                if (it) {
                    before = docked
                    docked = Docked(w, m, ++dockings)
                }
            }
        }
        if (!open) {
            w.dismiss()
            // It had taken the screen from the one there.
            synchronized(lock) { docked?.id }?.let(::undocked)
            return true
        }
        // Ahead of the news, at which the strip lets go of the page: the guest would hear that the window is hidden.
        bind(w)
        synchronized(lock) { publish() }
        before?.let { end(it.window) }
        sendOutput()
        return true
    }

    private fun end(w: DockedWindow) {
        unbind(w)
        w.dismiss()
    }

    /** The monitor window [id] is on; null for one on the phone. */
    fun monitorOf(id: Int): Monitor? = synchronized(lock) { docked?.takeIf { it.id == id }?.monitor }

    /** The number of window [id]'s docking, another each time; 0 for a window on the phone. */
    fun dockingOf(id: Int): Int = synchronized(lock) { docked?.takeIf { it.id == id }?.number ?: 0 }

    /** The window of docking [number]; null when that has ended. */
    fun windowOf(number: Int): DockedWindow? = synchronized(lock) { docked?.takeIf { it.number == number }?.window }

    /** Whether the person is typing into the docked window. */
    fun hasKeys(): Boolean = synchronized(lock) { docked?.window }?.focused == true

    /** Window [id] closes, or is to be on the phone: it isn't on a monitor any more, nor to go to one. */
    fun undocked(id: Int) {
        synchronized(lock) {
            if (left?.id == id) left = null
            // The next guest may have a window by this id before the monitor is asked again.
            if (wanted == id) wanted = 0
        }
        off(id)
    }

    /** Takes window [id] off its monitor; nothing for one on the phone. */
    private fun off(id: Int) {
        val w = synchronized(lock) {
            val d = docked?.takeIf { it.id == id } ?: return
            docked = null
            publish()
            d.window
        }
        sendOutput()
        onMain("window ${id.u}: off the monitor") { end(w) }
    }

    /** Takes what's attached by now. A window whose monitor is back goes there again, if the person is here to see it. */
    private fun look() {
        val m = monitors.first()
        if (m?.displayId != _attached.value?.displayId) {
            declined = false
            offer()
        }
        val waits = synchronized(lock) { left?.takeIf { m != null && m.same(it.monitor) }?.also { left = null } }
        // Ahead of the news of the monitor, which would have it offered.
        if (waits != null && visible()) guard("window ${waits.id.u}: back to its monitor") { ask(waits.id, back = m) }
        _attached.value = m
    }

    fun monitorAdded() = look()

    fun monitorGone(displayId: Int) {
        look()
        val d = synchronized(lock) { docked?.takeIf { it.monitor.displayId == displayId } }
        // A window that was on its way back to it waits for it again.
        val m = d?.monitor ?: back?.takeIf { waiting && it.displayId == displayId } ?: return
        val id = d?.id ?: wanted
        off(id)
        // Unless it has just closed.
        synchronized(lock) { if (inApp(id) == true) left = Left(id, m) }
        timer.schedule(REPLUG_MS, forget)
    }

    fun monitorChanged(displayId: Int) {
        look()
        val d = synchronized(lock) { docked?.takeIf { it.monitor.displayId == displayId } } ?: return
        val now = monitors.of(displayId) ?: return monitorGone(displayId)
        if (now == d.monitor) return
        if (!now.same(d.monitor)) {
            if (!dock(d.id, now)) undocked(d.id)
            return
        }
        // A new refresh rate alone is the compositor's to know.
        synchronized(lock) {
            if (docked !== d) return
            docked = Docked(d.window, now, d.number)
        }
        sendOutput()
    }

    fun close() {
        timer.cancel(retry)
        timer.cancel(forget)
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

    companion object {
        // One dismissed a moment ago is gone within 50 ms, and the shell's activity is up within a second or two.
        const val RETRY_MS = 200L
        const val TRIES = 10

        // A loose cable's gap, or a cable moved to another port; past that the person has gone on without the monitor.
        const val REPLUG_MS = 10_000L
    }
}
