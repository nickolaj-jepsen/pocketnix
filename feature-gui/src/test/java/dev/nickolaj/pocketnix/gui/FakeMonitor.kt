package dev.nickolaj.pocketnix.gui

import android.content.Context
import android.content.ContextWrapper
import android.widget.FrameLayout
import dev.nickolaj.pocketnix.coreui.PageFlags
import dev.nickolaj.pocketnix.coreui.PageHost
import java.io.Closeable
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.MutableStateFlow

/** At most one [monitor], whose changes the test announces. */
internal class FakeMonitors(@Volatile var monitor: Monitor? = null) : Monitors {
    lateinit var added: (Int) -> Unit
    lateinit var changed: (Int) -> Unit
    lateinit var removed: (Int) -> Unit

    override fun first() = monitor
    override fun of(displayId: Int) = monitor?.takeIf { it.displayId == displayId }
    override fun listen(added: (Int) -> Unit, changed: (Int) -> Unit, removed: (Int) -> Unit): Closeable {
        this.added = added
        this.changed = changed
        this.removed = removed
        return Closeable {}
    }

    fun plugIn(m: Monitor) {
        monitor = m
        added(m.displayId)
    }

    fun unplug() {
        val gone = checkNotNull(monitor).displayId
        monitor = null
        removed(gone)
    }
}

/** A monitor's screen that takes every window, but for the next [refusals]. */
internal class FakeScreen : MonitorScreen {
    override var onLost: () -> Unit = {}
    override val shellOn = MutableStateFlow(0)
    override var bars = false

    @Volatile var refusals = 0

    /** Called as it takes a window. */
    var onShow: () -> Unit = {}

    /** Every window it took, in order. */
    val took = CopyOnWriteArrayList<FakeDocked>()

    /** How often it told of a refusal, and gave the phone the keys. */
    @Volatile var complaints = 0

    /** Whether the last complaint was that the shell is on the monitor. */
    @Volatile var shellThere = false

    @Volatile var toPhone = 0

    /** What it shows. */
    val shown: FakeDocked? get() = took.lastOrNull()?.takeUnless { it.dismissed }

    override fun show(id: Int, m: Monitor): DockedWindow? {
        if (refusals > 0) {
            refusals--
            return null
        }
        return FakeDocked(id, m).also {
            took += it
            onShow()
        }
    }

    override fun refused(shellThere: Boolean) {
        complaints++
        this.shellThere = shellThere
    }

    override fun toPhone() {
        toPhone++
    }

    override fun close() {}
}

internal class FakeDocked(override val windowId: Int, val monitor: Monitor) : DockedWindow {
    @Volatile var dismissed = false

    @Volatile var cursor = ""

    @Volatile override var focused = false
    val fullscreen = CopyOnWriteArrayList<Boolean>()
    override val surface: WindowSurface? = null
    override fun pad(context: Context, page: PageHost): PageWindow = FakePad(windowId)
    override fun dismiss() {
        dismissed = true
    }

    override fun toplevelChanged() {}
    override fun settingsChanged() {}
    override fun cursor(name: String) {
        cursor = name
    }

    override fun minimize() {}
    override fun fullscreen(on: Boolean) {
        fullscreen += on
    }
}

internal class FakePad(override val windowId: Int) : PageWindow {
    override val view = FrameLayout(ContextWrapper(null))
    override val surface: WindowSurface? = null
    override fun flags(f: PageFlags) {}
    override fun dismiss() {}
    override fun toplevelChanged() {}
    override fun settingsChanged() {}
    override fun cursor(name: String) {}
    override fun minimize() {}
    override fun fullscreen(on: Boolean) {}
}
