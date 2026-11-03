package dev.nickolaj.pocketnix.gui

import android.content.Context
import android.view.View
import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.agent.GuiConfig
import kotlinx.coroutines.flow.StateFlow

/**
 * One way of showing the guest's GUI: what the main screen and the window hosts
 * need of it. The `gui.backend` knob picks among those the agent advertises.
 * [GuiSession] is `wayland`, each guest window an Android window; `video` is the
 * whole desktop as one ([docs/video-protocol.md]).
 */
interface GuiBackend {
    /** The windows shown as tabs, in tab order. */
    val tabWindows: StateFlow<List<WindowTab>>

    /** Whether the backend's stream is up and has told the guest's state. */
    val ready: StateFlow<Boolean>

    /** The apps the guest offers. A backend with no launcher has none. */
    val catalog: AppCatalog

    /** The launcher's pinned and recent shortcuts. */
    val shortcuts: AppShortcuts

    /** Launches in flight. */
    val launches: Launches

    /** Per-app window settings. */
    val appSettings: AppSettings

    /** Takes the module's GUI settings; null with none. */
    fun config(c: GuiConfig?)

    /** Opens the stream through [dialer], and keeps it open until [stop]. */
    fun start(dialer: AgentDialer, hashes: Boolean)

    /** Ends the stream; [closeWindows] when the guest's windows end with it, as in [dev.nickolaj.pocketnix.core.Feature.detach]. */
    fun stop(closeWindows: Boolean)

    /** The view showing window [id] in a tab, until [release]. */
    fun tabView(context: Context, id: Int): View

    /** Gives back a [tabView]. */
    fun release(view: View)

    /** The surface showing window [id], or null while none does. */
    fun surfaceOf(id: Int): WindowSurface?

    /** Moves window [id] to [tab], or to a window of its own. */
    fun move(id: Int, tab: String)

    /** Asks window [id] to close: its app decides. */
    fun requestClose(id: Int)
}
