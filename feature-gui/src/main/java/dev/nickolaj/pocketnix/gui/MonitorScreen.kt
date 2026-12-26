package dev.nickolaj.pocketnix.gui

import android.content.Context
import dev.nickolaj.pocketnix.coreui.PageHost
import java.io.Closeable
import kotlinx.coroutines.flow.StateFlow

/** What shows a window on a monitor, one at a time. Main thread only. */
internal interface MonitorScreen : Closeable {
    /** Told when Android takes the screen, and the window on it, away. */
    var onLost: () -> Unit

    /** The display the shell itself is on, as far as Android tells. */
    val shellOn: StateFlow<Int>

    /** Whether Android's own bars show there too, as the person last chose. A window that's full screen hides them all the same. */
    var bars: Boolean

    /** Shows window [id] on [m], in place of what's there; null when Android refuses it, which may pass. */
    fun show(id: Int, m: Monitor): DockedWindow?

    /** Tells the person that Android kept refusing, which it does for as long as pocketnix itself is on the monitor ([shellThere]). */
    fun refused(shellThere: Boolean)

    /** Brings the shell to the front on the phone, and with it the keys, which stay with a monitor that had them. */
    fun toPhone()
}

/**
 * A window on a monitor, from one docking to its end. [dismiss] takes it off
 * the monitor, unless another is there by then, and can be called again.
 */
internal interface DockedWindow : WindowHost {
    /** The guest hears that the window has the focus, from the monitor or from its trackpad. */
    val focused: Boolean

    /** What works the window from the phone, on [page] of the strip. */
    fun pad(context: Context, page: PageHost): PageWindow
}
