package dev.nickolaj.pocketnix.ui.shell

import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.Requirement
import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.gui.AppEntry
import dev.nickolaj.pocketnix.gui.AppOpening
import dev.nickolaj.pocketnix.gui.Launch
import dev.nickolaj.pocketnix.gui.LaunchState
import dev.nickolaj.pocketnix.gui.Launches
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** An app that was started from the shell and has no window yet. [id] is its [Launch]'s, and [beside] its [Launched.beside]. */
internal data class Opening(val id: String, val app: AppEntry, val action: String, val newWindow: Boolean, val state: LaunchState, val beside: ColumnId? = null)

/**
 * Opens the guest's apps from the shell, and follows each until it has a window. The launcher's page and the overview
 * share one, so the page shows what the overview started. Main thread only.
 */
internal class AppOpener(
    private val scope: CoroutineScope,
    private val strip: StateFlow<Strip>,
    private val send: (StripEvent) -> Unit,
    /** The active one. */
    guest: StateFlow<GuestRecord>,
    /** Starts the guest if it's off; what it still needs when it can't. */
    private val startGuest: () -> List<Requirement>,
    /** [dev.nickolaj.pocketnix.gui.GuiSession.openApp], which leaves telling the strip to this. */
    private val openApp: (app: String, action: String, newWindow: Boolean) -> AppOpening,
    private val launches: Launches,
    /** The strip's name for a guest window that's in it. */
    private val keyOf: (window: Int) -> WindowKey?,
    /** Waits until the guest's apps start inside its desktop, and returns what opens that. */
    private val desktop: suspend () -> () -> Unit
) {
    private val _openings = MutableStateFlow<List<Opening>>(emptyList())

    /** Without those that got their window. A failed one stays until it's closed or tried again. */
    val openings: StateFlow<List<Opening>> = _openings.asStateFlow()

    private val _told = MutableStateFlow(0)

    /** Counts what the top of the launcher's page came to tell of: an app on its way, or what the guest needs first. */
    val told: StateFlow<Int> = _told.asStateFlow()

    private class Following(val job: Job) {
        /** [Strip.moves] when the person was last seen to wait for the window; null when they had left before it was started. */
        var moves: Long? = null
    }

    private val following = HashMap<String, Following>()

    init {
        scope.launch {
            // [LaunchState.SWITCHED] comes only to those that hadn't ended.
            guest.map { it.id }.distinctUntilChanged().drop(1).collect { guard("launches of another guest") { forgetFailed() } }
        }
    }

    /**
     * Opens [app] as [openApp] does, or goes on waiting for it if it's on its way. Its window takes the focus only if the
     * person waits for it in the launcher, where [toLauncher] takes them first: it then opens beside the page they were at.
     */
    fun open(app: AppEntry, action: String = "", newWindow: Boolean = false, toLauncher: Boolean = false) = open(app, action, newWindow, toLauncher, beside = (strip.value.focus as? Focus.On)?.column.takeIf { toLauncher })

    private fun open(app: AppEntry, action: String, newWindow: Boolean, toLauncher: Boolean, beside: ColumnId?) = guard("opening ${app.id}") {
        val same = _openings.value.filter { !newWindow && !it.newWindow && it.app.id == app.id && it.action == action }
        val waiting = same.firstOrNull { it.state !is LaunchState.Failed }
        if (waiting != null) {
            // The guest may have stopped since.
            val missing = startGuest()
            tell(toLauncher)
            if (missing.isEmpty()) expect(waiting.id, beside ?: waiting.beside)
            return@guard
        }
        for (o in same) close(o.id)
        when (val opening = openApp(app.id, action, newWindow)) {
            // Its window was picked, which the strip follows by itself.
            is AppOpening.Raised -> {}

            is AppOpening.Missing -> tell(toLauncher)

            is AppOpening.Launched -> {
                tell(toLauncher)
                follow(opening.launch, app, newWindow, beside)
            }
        }
    }

    /** Tries [id] again. */
    fun retry(id: String) {
        val o = _openings.value.firstOrNull { it.id == id } ?: return
        close(id)
        open(o.app, o.action, o.newWindow, toLauncher = false, o.beside)
    }

    /** The person stopped waiting for [id], or has read why it failed. */
    fun close(id: String) = guard("closing launch $id") {
        launches.cancel(id)
        drop(id)
    }

    private fun tell(toLauncher: Boolean) {
        if (toLauncher && strip.value.focus != Focus.Launcher) send(StripEvent.Go(Target.Launcher, By.USER))
        _told.update { it + 1 }
    }

    private fun expect(id: String, beside: ColumnId?) {
        if (strip.value.focus != Focus.Launcher) return
        send(StripEvent.Launch(id, beside))
        following[id]?.moves = strip.value.moves
    }

    private fun follow(launch: Launch, app: AppEntry, newWindow: Boolean, beside: ColumnId?) {
        val id = launch.id
        val job = scope.launch(start = CoroutineStart.LAZY) {
            launch {
                val openDesktop = desktop()
                guard("opening the desktop for ${app.id}") {
                    close(id)
                    openDesktop()
                }
            }
            launch.state.collect { s -> guard("launch $id") { changed(id, s) } }
        }
        following[id] = Following(job)
        _openings.update { it + Opening(id, app, launch.action, newWindow, launch.state.value, beside) }
        expect(id, beside)
        job.start()
    }

    private fun changed(id: String, s: LaunchState) {
        when {
            s is LaunchState.Activated -> {
                val moves = following[id]?.moves
                drop(id)
                val now = strip.value
                val key = keyOf(s.window) ?: return
                // A finger on the strip isn't torn from it: the wish is granted if it goes nowhere.
                if (moves == now.moves) send(StripEvent.Go(Target.Window(key), if (now.held) By.GUEST else By.USER))
            }

            // The person switched guests, and what the last one's apps do is no longer this page's.
            s is LaunchState.Failed && s.reason == LaunchState.SWITCHED -> drop(id)

            s is LaunchState.Opened || s == LaunchState.Cancelled -> drop(id)

            else -> _openings.update { all -> all.map { if (it.id == id) it.copy(state = s) else it } }
        }
    }

    private fun forgetFailed() {
        for (o in _openings.value) if (o.state is LaunchState.Failed) drop(o.id)
    }

    private fun drop(id: String) {
        _openings.update { all -> all.filter { it.id != id } }
        launches.forget(id)
        following.remove(id)?.job?.cancel()
    }
}
