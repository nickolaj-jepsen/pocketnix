package dev.nickolaj.pocketnix.gui

import dev.nickolaj.pocketnix.core.GuestLifecycle
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.Light
import dev.nickolaj.pocketnix.core.Requirement
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.peerText
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first

/** What became of a launch (gui-protocol.md, Launching). */
sealed interface LaunchState {
    /** Queued until a connection is ready, or sent and not answered. */
    data object Pending : LaunchState

    /** The compositor started its process. */
    data object Started : LaunchState

    /** Ended with a new window. */
    data class Opened(val window: Int) : LaunchState

    /** Ended by activating a window that already existed (a single-instance app's). */
    data class Activated(val window: Int) : LaunchState

    data class Failed(val reason: String, val message: String) : LaunchState

    data object Cancelled : LaunchState

    val ended: Boolean get() = this !is Pending && this !is Started

    companion object {
        const val UNKNOWN = "unknown"
        const val EXEC = "exec"
        const val TIMEOUT = "timeout"
        const val CLOSED = "closed"

        /** The app's own, no compositor's: another guest became active ([Launches.guestChanged]). */
        const val SWITCHED = "switched"
    }
}

/** One start of app-list entry [app], with [action] ("" for none). */
class Launch internal constructor(
    val id: String,
    val app: String,
    val action: String,
    /** A window the app already has will do. */
    internal val reuse: Boolean = false
) {
    private val _state = MutableStateFlow<LaunchState>(LaunchState.Pending)
    val state: StateFlow<LaunchState> = _state.asStateFlow()

    /** The compositor instance it was last sent to, or null while it never was. */
    internal var sentTo: String? = null

    internal fun set(s: LaunchState): Boolean {
        if (_state.value.ended) return false
        _state.value = s
        return true
    }
}

/** What [GuiSession.openApp] did. */
sealed interface AppOpening {
    /** It brought the app's newest window forward. */
    data class Raised(val window: Int) : AppOpening

    /** It started the app; who shows [launch] also ends it with [Launches.cancel] and [Launches.forget]. */
    data class Launched(val launch: Launch) : AppOpening

    /** The guest can't start yet: it needs [requirements]. */
    data class Missing(val requirements: List<Requirement>) : AppOpening
}

/**
 * The app's launches, by the protocol's rules: queued while no connection
 * has finished its replay, sent again after every replay until they end, so
 * a tap that boots the VM or outlives a reconnect still opens its window.
 * [send] queues a frame on the current connection. Thread-safe.
 */
class Launches(private val send: (ByteArray) -> Unit, private val newId: () -> String = { UUID.randomUUID().toString() }) {
    private val launches = LinkedHashMap<String, Launch>()
    private var ready = false
    private var instance: String? = null

    // Cancelled while disconnected after reaching [instance]: told after the next replay of that instance.
    private val cancelLater = LinkedHashSet<String>()

    /** With [reuse], [open], the app's newest window, will do: at once, or a newer one after the replay under way. */
    @Synchronized fun start(app: String, action: String = "", reuse: Boolean = false, open: Int? = null): Launch {
        val l = Launch(newId(), app, action, reuse)
        launches[l.id] = l
        if (ready) sendOrReuse(l, open)
        return l
    }

    @Synchronized operator fun get(id: String): Launch? = launches[id]

    /** The user stopped waiting: a launch not yet ended is cancelled, its process stopped if it has no window. */
    @Synchronized fun cancel(id: String) {
        val l = launches[id] ?: return
        if (!l.set(LaunchState.Cancelled)) return
        val to = l.sentTo ?: return
        if (to != instance) return
        if (ready) send(Gui.launchCancel(id)) else cancelLater += id
    }

    /** Drops an ended launch nobody waits on any more. */
    @Synchronized fun forget(id: String) {
        if (launches[id]?.state?.value?.ended == true) launches.remove(id)
    }

    /** A connection said hello: its replay follows. */
    @Synchronized fun connected(instance: String) {
        ready = false
        // A new compositor knows no earlier launch: they start afresh after its replay.
        if (instance != this.instance) cancelLater.clear()
        this.instance = instance
    }

    @Synchronized fun disconnected() {
        ready = false
    }

    /**
     * Another guest is active: every launch not yet ended fails with
     * [LaunchState.SWITCHED], as the next guest's replay must not start it.
     * What the old compositor started is left to it, with no link to tell it.
     */
    @Synchronized fun guestChanged() {
        ready = false
        instance = null
        cancelLater.clear()
        // A copy: who follows one may forget it as it hears.
        for (l in launches.values.toList()) l.set(LaunchState.Failed(LaunchState.SWITCHED, ""))
    }

    /**
     * The replay ended: tells of cancels it missed and sends every launch still waiting. One that was never sent and may
     * [Launch.reuse] a window ends with the one its app has in [open], the newest window of each app.
     */
    @Synchronized fun ready(open: Map<String, Int> = emptyMap()) {
        ready = true
        for (id in cancelLater) send(Gui.launchCancel(id))
        cancelLater.clear()
        // A copy: who follows one may forget it as it hears.
        for (l in launches.values.toList()) {
            if (l.state.value.ended) continue
            sendOrReuse(l, open[l.app])
        }
    }

    /** A toplevel arrived; returns the launch it ended, if this was a window naming a launch that waited. */
    @Synchronized fun toplevel(t: GuiMessage.Toplevel): Launch? {
        if (t.isDialog || t.launch.isEmpty()) return null
        return launches[t.launch]?.takeIf { it.set(LaunchState.Opened(t.id)) }
    }

    /** Returns the launch [m] ended, if any. */
    @Synchronized fun activate(m: GuiMessage.Activate): Launch? {
        if (m.launch.isEmpty()) return null
        return launches[m.launch]?.takeIf { it.set(LaunchState.Activated(m.window)) }
    }

    @Synchronized fun started(id: String) {
        val l = launches[id] ?: return
        if (l.state.value == LaunchState.Pending) l.set(LaunchState.Started)
    }

    /** Returns the launch [m] ended, if any. */
    @Synchronized fun failed(m: GuiMessage.LaunchFailed): Launch? = launches[m.id]?.takeIf { it.set(LaunchState.Failed(m.reason, peerText(m.message))) }

    private fun sendOrReuse(l: Launch, open: Int?) {
        if (open != null && l.reuse && l.sentTo == null) l.set(LaunchState.Activated(open)) else sendLaunch(l)
    }

    private fun sendLaunch(l: Launch) {
        l.sentTo = instance
        send(Gui.launch(l.id, l.app, l.action))
    }
}

/**
 * Makes guest [to] active, and returns once [active] says it is: a stop in
 * progress finishes first, past [GuestLifecycle.activate]'s return. False when
 * it refused.
 */
internal suspend fun GuestLifecycle.activateAndWait(to: String, active: StateFlow<GuestRecord>): Boolean {
    if (!activate(to)) return false
    active.first { it.id == to }
    return true
}

/**
 * What a launch's splash says, and whether it ended without a window. With [needsApp] what's wrong is the host's, which
 * pocketnix shows and can put right.
 */
data class SplashStatus(val text: String, val failed: Boolean = false, val canRetry: Boolean = false, val needsApp: Boolean = false)

/**
 * The option that turns desktop apps on, of the module that a guest this phone [boots] has, or a machine: null for a guest
 * the app looks after ([managed]), as the app has a switch for them.
 */
fun guiOption(boots: Boolean, managed: Boolean): String? = when {
    !boots -> "pocketnix.remote.gui.enable"
    managed -> null
    else -> "pocketnix.guest.gui.enable"
}

/** Why a host has no apps; [option] is what turns them on ([guiOption]). */
fun guiOff(option: String?): String = "Desktop apps are off." + option?.let { " $it turns them on." }.orEmpty()

/** Why a VM has no apps while [DesktopApps.COMING]; the rebuild may be under way, wait for the VM or an answer, or have failed. */
const val GUI_COMING = "Desktop apps aren't on yet. The VM has to finish a rebuild first."

/** Why app-list entry [name] can't launch any more on [host]. */
fun appGone(name: String, host: String): String = "$name is no longer on $host."

/** The splash when [host] still needs something before it can start. */
fun cantStart(host: GuestRecord): SplashStatus = SplashStatus("${if (host is GuestRecord.Local) "The VM can't start" else "Can't connect to ${host.name}"} yet: pocketnix shows what's missing.", failed = true, needsApp = true)

/** Why [name]'s launch on [host] ended without a window. */
fun launchFailed(name: String, host: String, why: LaunchState.Failed): SplashStatus = when (why.reason) {
    LaunchState.UNKNOWN -> SplashStatus(appGone(name, host), failed = true)
    LaunchState.CLOSED -> SplashStatus("$name opened and closed its window while pocketnix was away.", failed = true, canRetry = true)
    LaunchState.SWITCHED -> SplashStatus("You switched to another host before $name started.", failed = true, canRetry = true)
    LaunchState.TIMEOUT -> SplashStatus("$name opened no window. ${why.message}".trim(), failed = true, canRetry = true)
    else -> SplashStatus("$name couldn't start. ${why.message}".trim(), failed = true, canRetry = true)
}

/**
 * The splash's line for launching [name] on [host]: [guest] booting or connecting, the GUI stream
 * connecting, the app starting, or why none of it worked. [apps] is what is known
 * of the host's desktop apps ([desktopApps]), and [guiOption] what turns them on;
 * [guiReady] that the GUI stream finished a replay.
 */
fun splashStatus(
    name: String,
    host: String,
    guest: GuestStatus,
    apps: DesktopApps?,
    guiReady: Boolean,
    launch: LaunchState,
    guiOption: String?
): SplashStatus = when {
    launch is LaunchState.Failed -> launchFailed(name, host, launch)
    launch.ended -> SplashStatus("Opening $name…")
    guest.phase.off -> SplashStatus(guest.long, failed = true, canRetry = true, needsApp = true)
    guest.phase is VmPhase.Refused -> SplashStatus(guest.long, failed = true, needsApp = true)
    guest.phase == VmPhase.Starting || guest.phase == VmPhase.Booting -> SplashStatus(if (guest.boots) "Starting the VM…" else "Connecting…")
    guest.phase !is VmPhase.Running -> SplashStatus(guest.long, needsApp = guest.light == Light.FAILED)
    apps == DesktopApps.OFF -> SplashStatus(guiOff(guiOption), failed = true, needsApp = true)
    apps == DesktopApps.COMING -> SplashStatus(GUI_COMING, needsApp = true)
    !guiReady -> SplashStatus("Getting $name's screen ready…")
    else -> SplashStatus("Starting $name…")
}
