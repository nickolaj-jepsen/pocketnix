package dev.nickolaj.pocketnix

import android.util.Log
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStore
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
    data class Unreachable(val reason: String) : WatchState

    /** Its agent knows no watch, so this one ended. */
    data object TooOld : WatchState

    /** Retrying can't help, so it ended. */
    data class Failed(val reason: String) : WatchState
}

/**
 * The links to the remotes of [store] that the user wants watched
 * ([GuestRecord.Remote.watch]) and that have no live session: each brings
 * its machine's notifications to [notify] and takes their answers back, and
 * carries nothing else, whatever the machine sends. None is dialed before
 * [resume].
 *
 * A machine whose session just ended is left alone for [restMs], as the person
 * who pressed Disconnect may connect again, and one in front whose connect
 * failed isn't dialed beside that until it's left.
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
    /** The active guest's last start or connect failed. */
    private val activeFailed: StateFlow<Boolean>,
    private val restMs: Long = REST_MS,
    /** What reaches a remote, or null where this build can't; its callbacks are `watchDialer`'s, and may come on any thread. */
    private val dialerTo: (GuestRecord.Remote, onDial: (String?) -> Unit, onFatal: (String) -> Unit) -> RemoteDialer?
) {
    private val watches = LinkedHashMap<String, Watch>()
    private var resumed = false

    // The machines whose session ended a moment ago, and what ends their rest.
    private val resting = HashMap<String, Job>()
    private var live = emptySet<String>()

    // Who could have questions on the phone that only a watch can answer.
    private var opted = emptySet<String>()

    private val _states = MutableStateFlow<Map<String, WatchState>>(emptyMap())

    /** How each watch is doing, by guest id. */
    val states: StateFlow<Map<String, WatchState>> = _states.asStateFlow()

    private val _running = MutableStateFlow<List<GuestRecord.Remote>>(emptyList())

    /** The remotes whose watch is up or still trying, which needs the app's process. */
    val running: StateFlow<List<GuestRecord.Remote>> = _running.asStateFlow()

    private val _due = MutableStateFlow(false)

    /** A watch follows on a session that is live or has just ended, so the process is to outlast that. */
    val due: StateFlow<Boolean> = _due.asStateFlow()

    init {
        main.launch { merge(store.guests, store.active, connected, activeFailed).collect { follow() } }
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
        rest(connected.value)
        val failed = store.active.value.id.takeIf { activeFailed.value }
        val on = store.guests.value.filterIsInstance<GuestRecord.Remote>().filter { it.watch }.associateBy { it.id }
        val without = on - live
        val wanted = if (resumed) without else emptyMap()
        for ((id, w) in watches.toMap()) {
            if (wanted[id] == w.record) continue
            watches -= id
            w.close()
        }
        // Turned off or removed: nothing is left to answer their questions.
        for (id in opted - on.keys) notify.unwatch(id, withdraw = true)
        opted = without.keys
        for ((id, record) in wanted) if (id !in watches && id !in resting && id != failed) Watch(record).also { watches[id] = it }.start()
        _due.value = resumed && on.keys.any { it in live || (it in resting && it != failed) }
        publish()
    }

    private fun rest(now: Set<String>) {
        for (id in now) resting.remove(id)?.cancel()
        for (id in live - now) {
            resting[id] = main.launch {
                delay(restMs)
                resting -= id
                follow()
            }
        }
        live = now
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
            is WatchState.Unreachable -> "unreachable reason=${s.reason}"
            is WatchState.Failed -> "failed reason=${s.reason}"
        }
        "watch ${r.id} state=$state"
    }

    /** One remote's link, from [start] until [close] or its own end. */
    private inner class Watch(val record: GuestRecord.Remote) {
        // Its end drops what its dialer still has to say.
        private val scope = CoroutineScope(main.coroutineContext + SupervisorJob(main.coroutineContext[Job]))
        val channel = ControlChannel(scope, appVersion, keepaliveMs = WATCH_KEEPALIVE_MS, stream = Wire.STREAM_WATCH, maxSlowBackoffMs = MAX_BACKOFF_MS)
        private var dialer: RemoteDialer? = null
        private var dialFailure: String? = null

        var state: WatchState = WatchState.Connecting
            private set
        val ended: Boolean get() = state == WatchState.TooOld || state is WatchState.Failed

        fun start() {
            val d = dialerTo(record, { failure -> dialed(failure) }, { reason -> scope.launch { end(WatchState.Failed(reason)) } })
                ?: return end(WatchState.Failed("This build can't reach ${record.name}."))
            dialer = d
            notify.watch(record.id, channel, scope)
            // Before the start, and at once: the events have no replay, and the first come with the Hello.
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                channel.events.collect { ev -> guard("a push from a watched guest") { notify.pushed(record.id, ev) } }
            }
            channel.start(d)
            scope.launch { channel.link.collect { settle() } }
        }

        private fun dialed(failure: String?) {
            scope.launch {
                dialFailure = failure
                settle()
            }
        }

        private fun settle() {
            when (val link = channel.link.value) {
                is ControlChannel.Link.Refused -> return end(if (link.code == Wire.CODE_UNKNOWN_STREAM) WatchState.TooOld else WatchState.Failed("The agent refused: ${link.reason}"))
                is ControlChannel.Link.Up -> state = WatchState.Up
                ControlChannel.Link.Down -> state = dialFailure?.let(WatchState::Unreachable) ?: WatchState.Connecting
            }
            publish()
        }

        private fun end(last: WatchState) {
            state = last
            close()
            publish()
        }

        fun close() {
            channel.stop()
            dialer?.close()
            // Its questions stay for the link that may follow: a session's, or the next watch.
            notify.unwatch(record.id)
            scope.cancel()
        }
    }

    internal companion object {
        private const val TAG = "Watches"

        /** A machine asleep for hours is asked after this rarely; the app coming back or a new network asks at once. */
        private const val MAX_BACKOFF_MS = 300_000L

        /** Longer than someone takes who disconnects to connect again. */
        const val REST_MS = 10_000L

        /** Of a line that lists several. */
        private const val SESSION_NAME_MAX = 40
    }
}
