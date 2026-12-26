package dev.nickolaj.pocketnix.gui

import android.content.Context
import android.os.Handler
import android.util.Log
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.R as CoreR
import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.WindowKind
import dev.nickolaj.pocketnix.core.guard
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first

/**
 * Owns open window views, popped-out state, launch splash ownership, window list publishing, and host binding/raising.
 * Shares [lock] with [GuiSession] and [GuiState].
 */
internal class GuiWindowRegistry(
    private val app: Context,
    private val lock: Any,
    private val state: GuiState,
    private val tasks: WindowTasks,
    private val main: Handler,
    private val guest: () -> GuestRecord,
    private val streamGuest: () -> String,
    private val isReady: () -> Boolean,
    private val send: (ByteArray) -> Unit,
    private val requestFocus: () -> (WindowKey, Boolean) -> Unit,
    /** Takes a window off the monitor; nothing for one on the phone. */
    private val undock: (Int) -> Unit,
    /** [MonitorDock.dockingOf]. */
    private val dockingOf: (Int) -> Int,
    /** [MonitorDock.hasKeys]. */
    private val monitorHasKeys: () -> Boolean,
    private val onMain: (String, () -> Unit) -> Unit
) {
    class View(
        val id: Int,
        /** The guest and the compositor instance it's a window of. */
        val guest: String,
        val instance: String,
        /** The connection's replay brought it, and isn't over. */
        var replaying: Boolean
    ) {
        /** It was there before this connection, and no one here waited for it. */
        @Volatile var restored = replaying

        @Volatile var host: WindowHost? = null

        /** Under [lock], as [replaying] is. */
        var renderer: WindowRenderer? = null

        /** The last `window` message, re-sent on every connect; written on the main thread only. */
        @Volatile var sent: WindowState? = null

        @Volatile var title = ""

        /** The user closed its activity and the client was asked to close; written on the main thread only. */
        var closeAsked = false

        /** The task of its last activity, to bring it forward; -1 for none. */
        @Volatile var taskId = -1

        /** Full screen as the client last asked or the user last set it, for a host that binds later. Written on the main thread only. */
        @Volatile var fullscreen = false

        /** The client's cursor, for a host that binds later. Main thread only. */
        var cursor = "default"
    }

    // Concurrent so the main thread can read a window's fields without waiting for a commit to apply.
    val views = ConcurrentHashMap<Int, View>()

    // The windows the user took out of the strip, under [lock].
    private val popped = HashSet<Int>()

    // The splash waiting on each launch, by launch id.
    val owners = ConcurrentHashMap<String, GuiWindowActivity>()

    private val _stripWindows = MutableStateFlow<List<GuiWindow>>(emptyList())
    val stripWindows: StateFlow<List<GuiWindow>> = _stripWindows.asStateFlow()

    private val _windows = MutableStateFlow(GuiWindows(guest().id))
    val windows: StateFlow<GuiWindows> = _windows.asStateFlow()

    /** Under [lock]: whether [w] shows in the strip, and not in a task of its own. One on a monitor does, as its trackpad. */
    fun inApp(w: GuiState.Window): Boolean = w.id !in popped

    fun inApp(id: Int): Boolean = synchronized(lock) { state.windows[id]?.let(::inApp) } == true

    /** Under [lock]: the windows changed, where they show, or what's known of them. */
    fun publish() {
        // An id can come back for another window.
        popped.retainAll(state.windows.keys)
        val ready = isReady()
        val host = guest().id
        // One without a view is closing.
        val (inApp, ownTask) = state.windows.values.filter { views.containsKey(it.id) }.partition(::inApp)
        fun told(w: GuiState.Window) = ready || views[w.id]?.replaying != true
        _stripWindows.value = inApp.map(::guiWindow)
        _windows.value = GuiWindows(
            host,
            inApp.filter(::told).map(::guiWindow),
            ownTask.filter(::told).map(::guiWindow),
            // A link to the guest before this one says nothing of this one's.
            complete = ready && streamGuest() == host
        )
    }

    private fun guiWindow(w: GuiState.Window): GuiWindow {
        val v = views[w.id]
        val docking = dockingOf(w.id)
        return GuiWindow(
            w.id,
            w.toplevel.tab,
            titleOf(w.toplevel),
            app = w.toplevel.app,
            launch = w.toplevel.launch,
            host = v?.guest.orEmpty(),
            instance = v?.instance.orEmpty(),
            restored = v?.restored == true,
            docking = docking,
            fullscreen = docking != 0 && v?.fullscreen == true
        )
    }

    fun title(id: Int): String = views[id]?.title?.ifEmpty { null } ?: app.getString(CoreR.string.app_name)

    fun titleOf(t: GuiMessage.Toplevel): String = t.title.ifEmpty { t.appId }

    /** What the strip knows window [id] by; null for one that's gone. */
    fun keyOf(id: Int): WindowKey? = views[id]?.let(::keyOf)

    private fun keyOf(v: View) = WindowKey(v.guest, WindowKind.WINDOW, windowKeyId(v.instance, v.id))

    /** The client or the user takes window [id] in or out of full screen. */
    fun setFullscreen(id: Int, on: Boolean) {
        val v = views[id] ?: return
        v.fullscreen = on
        v.host?.fullscreen(on)
        // The strip hears of a page's from the page.
        if (dockingOf(id) != 0) synchronized(lock) { publish() }
    }

    fun setCursor(id: Int, name: String) {
        val v = views[id] ?: return
        v.cursor = name
        v.host?.cursor(name)
    }

    fun hide(v: View) {
        v.sent = v.sent?.copy(focused = false, visible = false)?.also { send(Gui.window(it)) }
    }

    fun openWindow(id: Int) = onMain("window ${id.u}: open") {
        val v = views[id] ?: return@onMain
        if (v.host != null) return@onMain
        if (inApp(id)) {
            if (!tasks.visible && !v.restored) tasks.notify(v.instance, id, title(id), inApp = true)
            return@onMain
        }
        val instance = synchronized(lock) { state.instance?.takeIf { id in state.windows } } ?: return@onMain
        if (tasks.visible) {
            Log.i(TAG, "window ${id.u}: opening")
            tasks.open(instance, id)
        } else {
            Log.i(TAG, "window ${id.u}: no pocketnix window is visible; posting a notification")
            tasks.notify(instance, id, title(id), inApp = false)
        }
    }

    fun launchPending() = onMain("launching waiting windows") {
        if (!tasks.visible) return@onMain
        val ids = synchronized(lock) {
            state.windows.values.filterNot(::inApp).map { it.id }
                .filter { id -> views[id]?.let { it.host == null && !it.closeAsked } == true }
        }
        for (id in ids) if (!tasks.has(id, views[id]?.taskId ?: -1)) openWindow(id)
    }

    fun closeWindow(id: Int) {
        val v = synchronized(lock) {
            views.remove(id)?.also {
                it.renderer?.destroy()
                it.renderer = null
            }
        }
        undock(id)
        onMain("window ${id.u}: close") {
            tasks.unnotify(id)
            val h = v?.host
            if (h != null) h.dismiss() else tasks.remove(id, v?.taskId ?: -1)
        }
    }

    fun bind(h: WindowHost, taskId: Int, instance: String, id: Int): Boolean = guard("window ${id.u}: bind", false) {
        if (!bindHost(h, id) { instance == state.instance && !inApp(it) }) return@guard false
        views[id]?.taskId = taskId
        // Later: its surface is still to be made.
        onMain("window ${id.u}: cursor") { views[id]?.takeIf { it.host === h }?.let { h.cursor(it.cursor) } }
        true
    }

    fun bindPage(h: WindowHost, id: Int, instance: String): Boolean = guard("window ${id.u}: bind a page", false) {
        if (!bindHost(h, id) { instance == state.instance && inApp(it) && dockingOf(id) == 0 }) return@guard false
        // Later: a page is still being made here, and the strip has yet to get it.
        onMain("window ${id.u}: as its client has it") {
            views[id]?.takeIf { it.host === h }?.let {
                h.fullscreen(it.fullscreen)
                h.cursor(it.cursor)
            }
        }
        true
    }

    /** Makes [h] the host of its window while that's docked; its page then only works it. */
    fun bindMonitor(h: DockedWindow) = guard("window ${h.windowId.u}: bind the monitor") {
        if (bindHost(h, h.windowId) { dockingOf(it.id) != 0 }) views[h.windowId]?.let { h.cursor(it.cursor) }
    }

    private inline fun bindHost(h: WindowHost, id: Int, ok: (GuiState.Window) -> Boolean): Boolean {
        val previous = synchronized(lock) {
            val w = state.windows[id] ?: return false
            if (!ok(w)) return false
            val v = views[id] ?: return false
            v.host.also { v.host = h }
        }
        views[id]?.closeAsked = false
        previous?.takeIf { it !== h }?.dismiss()
        tasks.unnotify(id)
        return true
    }

    fun unbind(h: WindowHost, userClosed: Boolean) = guard("window ${h.windowId.u}: unbind") {
        val id = h.windowId
        val v = views[id] ?: return@guard
        synchronized(lock) {
            if (v.host !== h) return@guard
            v.host = null
            v.renderer?.destroy()
            v.renderer = null
        }
        hide(v)
        if (!userClosed) return@guard
        v.closeAsked = true
        send(Gui.close(id))
        // The client may keep it (an unsaved document): bring it back.
        main.postDelayed({
            guard("window ${id.u}: relaunch") {
                v.closeAsked = false
                val stays = synchronized(lock) { state.windows.containsKey(id) } && views[id]?.let { it.host == null } == true
                if (stays) openWindow(id)
            }
        }, RELAUNCH_MS)
    }

    fun popOut(id: Int) = guard("window ${id.u}: pop out") {
        undock(id)
        synchronized(lock) {
            if (id !in state.windows || !popped.add(id)) return@guard
            publish()
        }
        onMain("window ${id.u}: out of the strip") {
            (views[id]?.host as? WindowPageView)?.release()
            openWindow(id)
        }
    }

    fun popIn(id: Int) = guard("window ${id.u}: pop in") {
        synchronized(lock) {
            if (!popped.remove(id)) return@guard
            publish()
        }
        onMain("window ${id.u}: into the strip") {
            tasks.unnotify(id)
            val v = views[id] ?: return@onMain
            when (val h = v.host) {
                null, is DockedWindow -> tasks.remove(id, v.taskId)
                is WindowPageView -> {}
                else -> h.dismiss()
            }
            v.taskId = -1
            showInStrip(v)
        }
    }

    private fun showInStrip(v: View, byGuest: Boolean = false) {
        requestFocus()(keyOf(v), byGuest)
        // It would take the keys from the monitor.
        if (tasks.visible && !(byGuest && monitorHasKeys())) tasks.showMainScreen()
    }

    fun own(id: String, a: GuiWindowActivity) {
        owners[id] = a
    }

    fun disown(id: String, a: GuiWindowActivity) {
        owners.remove(id, a)
    }

    fun bindLaunched(a: GuiWindowActivity, window: Int): Boolean = guard("window ${window.u}: bind a launch", false) {
        val instance = synchronized(lock) {
            val v = views[window] ?: return@guard false
            if (v.host != null && v.host !== a) return@guard false
            state.instance
        } ?: return@guard false
        bind(a, a.taskId, instance, window)
    }

    fun raise(window: Int, byGuest: Boolean = false) {
        if (!tasks.visible) return
        val v = views[window] ?: return
        if (inApp(window)) return showInStrip(v, byGuest)
        if (v.host != null && tasks.toFront(v.taskId)) return
        openWindow(window)
    }

    suspend fun awaitRaisable(window: Int, visible: Flow<Boolean>) {
        combine(visible, _stripWindows, _windows) { inSight, _, _ ->
            synchronized(lock) { window !in state.windows || (inSight && views[window]?.replaying != true) }
        }.first { it }
    }

    fun raiseLaunched(window: Int, opened: Boolean, watching: Boolean) {
        if (watching) return raise(window)
        if (!opened) raise(window, byGuest = true)
    }

    private companion object {
        const val TAG = "GuiWindowRegistry"
        const val RELAUNCH_MS = 2_000L
    }
}
