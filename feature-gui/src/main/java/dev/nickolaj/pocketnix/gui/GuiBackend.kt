package dev.nickolaj.pocketnix.gui

import android.content.Context
import android.graphics.Bitmap
import android.view.SurfaceControl
import android.view.View
import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.agent.GuiConfig
import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.coreui.PageHost
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject

/**
 * One way of showing the guest's GUI: what the main screen, the tile and the
 * window hosts need of it. The `gui.backend` knob picks among those the agent
 * advertises. [GuiSession] is `wayland`, each guest window a page of its own;
 * `video` is the whole desktop as one (docs/video-protocol.md).
 */
interface GuiBackend {
    /** The windows in the strip, in the order they mapped. */
    val stripWindows: StateFlow<List<GuiWindow>>

    /** Whether the backend's stream is up and has told the guest's state. */
    val ready: StateFlow<Boolean>

    /** The launcher's parts; null for a backend whose apps start inside it. */
    val launcher: GuiLauncher?

    /** Whether a window can leave the strip for an Android window of its own ([popOut]). */
    val canMoveOut: Boolean

    /** Whether a monitor is attached that [showOnMonitor] can show a window on. */
    val canShowOnMonitor: Boolean get() = false

    /** Whether closing a window now ends the guest's desktop and every app in it, so the user is asked first. */
    val closeEndsDesktop: Boolean

    /** Per-app window settings; a backend with one window keeps them under its one key. */
    val appSettings: AppSettings

    /** Requests that the shell focus a window of this backend; `byGuest` is true when a guest program asked. */
    var requestFocus: (WindowKey, Boolean) -> Unit

    /** Takes the module's GUI settings; null with none. */
    fun config(c: GuiConfig?)

    /**
     * Makes the backend ready to connect through [dialer]. `wayland` connects at
     * once and stays connected until [stop]. `video` waits for [open], as its
     * stream starts a desktop, or redials a desktop it had open.
     */
    fun start(dialer: AgentDialer, hashes: Boolean)

    /** The user asked to see the GUI. */
    fun open() {}

    /** Another guest is active: what the backend keeps per guest takes over. */
    fun guestChanged()

    /** Ends the stream; [closeWindows] when the guest's windows end with it, as in [dev.nickolaj.pocketnix.core.Feature.detach]. */
    fun stop(closeWindows: Boolean)

    /** What shows [window] on [page] of the strip, until [release] of its view. */
    fun pageView(context: Context, page: PageHost, window: GuiWindow): PageWindow

    /** Gives back the view of a [pageView]. Can be called again. */
    fun release(view: View)

    /** The surface showing window [id], or null while none does. */
    fun surfaceOf(id: Int): WindowSurface?

    /** Hands [done] a picture of what [h] shows at [scale], on the main thread; null when there's none to take, as of what's in video. */
    fun still(h: WindowHost, scale: Float, done: (Bitmap?) -> Unit) = done(null)

    /** Whether a text input in window [id] has the focus. */
    fun typing(id: Int): Boolean

    /** Whether window [id] is to be full screen, as its app or the user last asked. Main thread only. */
    fun fullscreen(id: Int): Boolean

    /** The user takes window [id] in or out of full screen, which what shows it hears. Main thread only. */
    fun setFullscreen(id: Int, on: Boolean)

    /** Takes window [id] out of the strip, to an Android window of its own; nothing for one that's out, or without [canMoveOut]. */
    fun popOut(id: Int) {}

    /** Whether window [id] shows on a monitor, its page in the strip being the trackpad. */
    fun onMonitor(id: Int): Boolean = false

    /** Shows window [id] on the monitor, in place of a window already there. Main thread only. */
    fun showOnMonitor(id: Int) {}

    /** Brings window [id] back from its monitor to its page in the strip. Main thread only. */
    fun showOnPhone(id: Int) {}

    /** Whether Android's own bars show beside a window on a monitor. Main thread only. */
    var monitorBars: Boolean
        get() = false
        set(_) {}

    /**
     * Asks window [id] to close. `wayland` asks its app, which decides. `video`
     * ends the desktop and its apps; see [closeEndsDesktop].
     */
    fun requestClose(id: Int)

    /** What ending the windows would end, for a warning before a stop. */
    fun windowTitles(): List<String>

    /** The key window settings are stored under for window [id]. */
    fun appKey(id: Int): String

    /** Whether touch reaches window [id]. */
    fun hasTouch(id: Int): Boolean

    /** Counters for `pocketnix control stats`. */
    fun stats(): JSONObject

    /** Lines for `pocketnix control dump`. */
    fun dump(): List<String>
}

/** What a touch does in window [id]: a client without wl_touch gets Pointer mode in place of Touch (gui-protocol.md, Touch). */
internal fun GuiBackend.inputInEffect(id: Int): InputMode {
    val chosen = appSettings.of(appKey(id)).input
    return if (chosen == InputMode.TOUCH && !hasTouch(id)) InputMode.POINTER else chosen
}

/** What the launcher needs of a backend that lists and starts apps. */
interface GuiLauncher {
    /** The apps the guest offers. */
    val catalog: AppCatalog

    /** The launcher's pinned and recent shortcuts. */
    val shortcuts: AppShortcuts

    /** Launches in flight. */
    val launches: Launches

    /** An app icon's size in pixels. */
    fun iconSize(large: Boolean): Int
}

/** What a window's surface and keyboard need of the backend showing it. */
interface WindowSession {
    val currentTextInput: TextInputState

    /** Whether Trackpad mode's cursor is the app's to draw; `video`'s picture includes it. */
    val drawsCursor: Boolean

    /** What the guest's keyboard was last told of modifiers and locks, by any of the session's windows. */
    val modifiers: GuestModifiers

    /**
     * Sends one frame to the guest; dropped while not connected. Its positions are
     * in window pixels as [WindowSurface] has them: a backend whose guest counts
     * differently (`video` at a stream smaller than its view) rescales them here.
     */
    fun send(frame: ByteArray)

    fun inputMode(id: Int): InputMode

    /** The scale window [id]'s preset gives it, before any fit. */
    fun presetScale(id: Int, density: Float): Float

    /** The scale at which the window fits a view of [width] by [height] now; [FitHold] says when to take it. */
    fun fitScale(id: Int, width: Int, height: Int, density: Float): Float

    /** The guest's size of window [id], in window pixels. */
    fun contentSize(id: Int): Pair<Int, Int>

    fun attach(h: WindowHost, parent: SurfaceControl, width: Int, height: Int)

    fun detach(h: WindowHost)

    fun windowState(h: WindowHost, s: WindowState)

    /** The next serial for an `ime` message. */
    fun nextImeSerial(): Int

    /** A key came from input device [deviceId]. */
    fun typedOn(deviceId: Int)
}
