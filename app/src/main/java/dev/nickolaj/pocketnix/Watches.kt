package dev.nickolaj.pocketnix

import android.util.Log
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStore
import dev.nickolaj.pocketnix.core.LinkFailure
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.core.peerText
import dev.nickolaj.pocketnix.engine.remote.RemoteDialer
import dev.nickolaj.pocketnix.engine.remote.WATCH_KEEPALIVE_MS
import dev.nickolaj.pocketnix.notify.NotifyFeature
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import org.json.JSONObject

/** How the watch of a machine is doing. */
sealed interface WatchState {
    data object Connecting : WatchState

    data object Up : WatchState

    /** The last dial failed, and another follows. */
    data class Unreachable(val reason: LinkFailure) : WatchState

    /** Its agent knows no watch, so this one ended. */
    data object TooOld : WatchState

    /** Retrying can't help, so it ended. */
    data class Failed(val reason: LinkFailure) : WatchState
}

/**
 * The links to the remotes of [store] that the user wants watched
 * ([GuestRecord.Remote.watch]) and that have no live session: each brings
 * its machine's notifications to [notify] and takes their answers back, and
 * carries nothing else, whatever the machine sends. None is dialed before
 * [resume].
 *
 * A machine whose session just ended, or whose connect failed, is left alone for
 * [restMs], as the person who pressed Disconnect or saw it fail may connect
 * again: it is never dialed for both at once.
 *
 * A link that drops is made again for as long as it's wanted. One that ended
 * for good keeps its [WatchState], and is tried again once its record changed,
 * or it was unwanted for a moment: turned off, or connected.
 *
 * Every member but the flows and [retryNow] runs on [main]'s dispatcher, the
 * main thread in the app.
 */
class Watches(
    private val store: GuestStore,
    private val notify: NotifyFeature,
    private val appVersion: String,
    private val main: CoroutineScope,
    /** Guest ids that already have a live full session and therefore don't need a redundant watch stream. */
    private val connected: StateFlow<Set<String>>,
    private val restMs: Long = REST_MS,
    /** What reaches a remote, or null where this build can't; its callbacks are `watchDialer`'s, and may come on any thread. */
    private val dialerTo: (GuestRecord.Remote, onDial: (LinkFailure?) -> Unit, onFatal: (LinkFailure) -> Unit) -> RemoteDialer?
) {
    private val watches = LinkedHashMap<String, Watch>()
    private var resumed = false

    // The machines to leave alone for a moment, and what ends their rest.
    private val resting = HashMap<String, Job>()
    private var live = emptySet<String>()

    // Who could have questions on the phone that a watch is to answer.
    private var opted = emptySet<String>()

    private val _states = MutableStateFlow<Map<String, WatchState>>(emptyMap())

    /** How each watch is doing, by guest id. */
    val states: StateFlow<Map<String, WatchState>> = _states.asStateFlow()

    private val _running = MutableStateFlow<List<GuestRecord.Remote>>(emptyList())

    /** The remotes whose watch is up or still trying, which needs the app's process. */
    val running: StateFlow<List<GuestRecord.Remote>> = _running.asStateFlow()

    private val _due = MutableStateFlow<List<GuestRecord.Remote>>(emptyList())

    /** Those whose watch follows on a session that is live or has just ended, so the process is to outlast that. */
    val due: StateFlow<List<GuestRecord.Remote>> = _due.asStateFlow()

    init {
        main.launch { merge(store.guests, connected).collect { follow() } }
    }

    /** From now on what's wanted is watched; until then a process started for something else opens no connection. */
    fun resume() {
        resumed = true
        follow()
    }

    /** Ends the waits between dials: see [ControlChannel.retryNow]. Any thread. */
    fun retryNow() {
        main.launch { for (w in watches.values) w.channel.retryNow() }
    }

    private fun follow() {
        followSessions(connected.value)
        val on = store.guests.value.filterIsInstance<GuestRecord.Remote>().filter { it.watch }.associateBy { it.id }
        val without = on - live
        val wanted = if (resumed) without else emptyMap()
        for ((id, w) in watches.toMap()) {
            val record = wanted[id]
            if (record == w.record) continue
            watches -= id
            w.close()
            // A host key confirmed after it ended this one comes with a connect.
            if (record != null && w.ended) rest(id)
        }
        // Turned off or removed: nothing is left to answer their questions.
        for (id in opted - on.keys) notify.unwatch(id, withdraw = true)
        opted = on.keys
        for ((id, record) in wanted) if (id !in watches && id !in resting) Watch(record).also { watches[id] = it }.start()
        _due.value = if (resumed) on.values.filter { it.id in live || it.id in resting } else emptyList()
        publish()
    }

    private fun followSessions(now: Set<String>) {
        for (id in now) resting.remove(id)?.cancel()
        for (id in live - now) rest(id)
        live = now
    }

    private fun rest(id: String) {
        resting[id] = main.launch {
            delay(restMs)
            resting -= id
            follow()
        }
    }

    private fun publish() {
        _states.value = watches.mapValues { it.value.state }
        _running.value = watches.values.filter { !it.ended }.map { it.record }
    }

    /** What each terminal session on watched guest [id]'s machine runs, or null when it couldn't be asked. */
    suspend fun sessions(id: String): List<String>? {
        val w = watches[id] ?: return null
        val list = try {
            w.channel.call(JSONObject().put("type", Wire.TYPE_SESSIONS)).optJSONArray("sessions")
        } catch (e: IOException) {
            Log.w(TAG, "sessions of $id: ${e.message}")
            null
        } ?: return null
        return (0 until minOf(list.length(), Wire.MAX_SESSIONS)).mapNotNull(list::optJSONObject).map { s ->
            listOf("command", "profile").map { peerText(s.optString(it), SESSION_NAME_MAX) }.firstOrNull(String::isNotBlank) ?: "shell"
        }
    }

    /** One line for each remote that's to be watched, for the debug dump. */
    fun dump(): List<String> = store.guests.value.filterIsInstance<GuestRecord.Remote>().filter { it.watch }.map { r ->
        val state = when (val s = watches[r.id]?.state) {
            null -> if (r.id in connected.value) "active" else "waiting"
            WatchState.Connecting -> "connecting"
            WatchState.Up -> "up"
            WatchState.TooOld -> "too-old"
            is WatchState.Unreachable -> "unreachable reason=${s.reason.message}"
            is WatchState.Failed -> "failed reason=${s.reason.message}"
        }
        "watch ${r.id} state=$state"
    }

    /** One remote's link, from [start] until [close] or its own end. */
    private inner class Watch(val record: GuestRecord.Remote) {
        // Its end drops what its dialer still has to say.
        private val scope = CoroutineScope(main.coroutineContext + SupervisorJob(main.coroutineContext[Job]))
        val channel = ControlChannel(scope, appVersion, keepaliveMs = WATCH_KEEPALIVE_MS, stream = Wire.STREAM_WATCH, maxSlowBackoffMs = MAX_BACKOFF_MS)
        private var dialer: RemoteDialer? = null
        private var dialFailure: LinkFailure? = null

        var state: WatchState = WatchState.Connecting
            private set
        val ended: Boolean get() = state == WatchState.TooOld || state is WatchState.Failed

        fun start() {
            val d = dialerTo(record, { failure -> dialed(failure) }, { reason -> scope.launch { end(WatchState.Failed(reason)) } })
                ?: return end(WatchState.Failed(LinkFailure("This build can't reach ${record.name}.", "this build can't reach it")))
            dialer = d
            notify.watch(record.id, channel, scope)
            // Before the start, and at once: the events have no replay, and the first come with the Hello.
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                channel.events.collect { ev -> guard("a push from a watched guest") { notify.pushed(record.id, ev) } }
            }
            channel.start(d)
            scope.launch { channel.link.collect { settle() } }
        }

        private fun dialed(failure: LinkFailure?) {
            scope.launch {
                dialFailure = failure
                settle()
            }
        }

        private fun settle() {
            when (val link = channel.link.value) {
                is ControlChannel.Link.Refused -> return end(if (link.code == Wire.CODE_UNKNOWN_STREAM) WatchState.TooOld else WatchState.Failed(LinkFailure("The agent refused: ${link.reason}", "refused: ${link.reason}")))
                is ControlChannel.Link.Up -> state = WatchState.Up
                ControlChannel.Link.Down -> state = dialFailure?.let(WatchState::Unreachable) ?: WatchState.Connecting
            }
            publish()
        }

        private fun end(last: WatchState) {
            state = last
            close(withdraw = true)
            publish()
        }

        /** Its questions stay for the link that may follow, a session's or the next watch, unless they're to [withdraw]. */
        fun close(withdraw: Boolean = false) {
            channel.stop()
            dialer?.close()
            notify.unwatch(record.id, withdraw)
            scope.cancel()
        }
    }

    internal companion object {
        private const val TAG = "Watches"

        /** A machine asleep for hours is asked after this rarely; the app coming back or a new network asks at once. */
        private const val MAX_BACKOFF_MS = 300_000L

        /** Longer than someone takes to connect again who disconnected, or whose connect failed. */
        const val REST_MS = 10_000L

        /** Of a line that lists several. */
        private const val SESSION_NAME_MAX = 40
    }
}
