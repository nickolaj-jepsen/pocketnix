package dev.nickolaj.pocketnix.agent

import android.util.Log
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.core.peerText
import dev.nickolaj.pocketnix.core.runSuspendCatching
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * The control stream, kept connected while started: the agent isn't up until
 * the guest has booted, and comes back after a restart. [config] keeps the
 * last config across a reconnect.
 */
class ControlChannel(
    private val scope: CoroutineScope,
    private val appVersion: String,
    /** How long the agent may be quiet before a ping; three times this without a word drops the stream. */
    private val keepaliveMs: Long = 15_000,
    /** The first wait between dials. */
    private val minBackoffMs: Long = MIN_BACKOFF_MS,
    /** In ms. It may run on through the phone's deep sleep, which a coroutine's delay doesn't. */
    private val now: () -> Long = System::currentTimeMillis,
    /** What the Hello asks for: a kind that speaks as the control stream does. */
    stream: String = Wire.STREAM_CONTROL,
    /** The longest wait between dials, once an agent has been absent for a while. */
    private val maxSlowBackoffMs: Long = MAX_SLOW_BACKOFF_MS,
    /** What the Hello says the app serves, which is what the agent takes this stream for. */
    private val features: Map<String, Int> = Protocol.FEATURES
) {
    sealed interface Link {
        data object Down : Link

        /**
         * [storageBalloon]: the agent caps the guest's free space at the phone's
         * (go/internal/protocol Hello). [features] is the agent's features map,
         * null from a legacy agent. [connection] differs per stream, so a
         * reconnect is a new value even to a collector that missed the drop.
         */
        data class Up(val agentVersion: String, val storageBalloon: Boolean = false, val features: Map<String, Int>? = null, val connection: Long = 0) : Link {
            /** Whether the agent serves [feature] at [version] or later; a legacy agent serves protocol 1's ([Protocol.LEGACY_FEATURES]). */
            fun serves(feature: String, version: Int = 1): Boolean = features.serves(feature, version)
        }

        /** The agent refused the Hello (e.g. a protocol mismatch); retrying won't help. [code] is [AgentException.code]. */
        data class Refused(val reason: String, val code: String? = null) : Link
    }

    private val _link = MutableStateFlow<Link>(Link.Down)
    val link: StateFlow<Link> = _link.asStateFlow()

    private val _answered = MutableStateFlow(false)

    /** An agent was there since the last [clear], also one that a collector of [link] missed. */
    val answered: StateFlow<Boolean> = _answered.asStateFlow()

    private val _config = MutableStateFlow<GuestConfig?>(null)
    val config: StateFlow<GuestConfig?> = _config.asStateFlow()

    private val _updates = MutableStateFlow<Updates?>(null)

    /** The agent's update state; pushed on connect and on every change. */
    val updates: StateFlow<Updates?> = _updates.asStateFlow()

    private val _wake = MutableStateFlow<Wake?>(null)

    /** The agent's last wake push; it comes on connect, so a stale one only outlives a dropped stream. */
    val wake: StateFlow<Wake?> = _wake.asStateFlow()

    private val _portListeners = MutableStateFlow<PortListeners?>(null)

    /**
     * The agent's last listener snapshot, pushed on connect and on change;
     * empty while forwardOffers is off. A dropped stream leaves the last one
     * in place.
     */
    val portListeners: StateFlow<PortListeners?> = _portListeners.asStateFlow()

    private val _events = MutableSharedFlow<JSONObject>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** The agent's other pushes (go/internal/protocol/integrations.go). */
    val events: SharedFlow<JSONObject> = _events.asSharedFlow()

    private var job: Job? = null
    private val connections = AtomicLong()

    /** What the agent said is taken under it, and [stop] cuts that off: what its thread still has in hand by then is no one's. */
    private val gate = Any()

    private val kind = stream

    @Volatile private var stream: AgentStream? = null
    private val requests = Mutex()

    /**
     * The request waiting for its answer, which has [type]'s type (pong for
     * ping) or is an error, and carries [id] from agents that echo it: a late
     * answer to a request that timed out mustn't settle the next one.
     */
    private class Pending(val type: String, val id: Int, val answer: CompletableDeferred<Result<JSONObject>>)

    @Volatile private var pending: Pending? = null
    private var nextId = 0

    /** Request types this stream's agent answered as unknown (it's older): not sent to it again. */
    private val unsupported: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    private fun Pending.answers(msg: JSONObject): Boolean = !msg.has("id") || msg.optInt("id") == id

    /** An agent that sends codes echoes every request's id, so its error without one (a line it couldn't read) answers none. */
    private fun stray(msg: JSONObject): Boolean = !msg.has("id") && msg.optString("code").isNotEmpty()

    // Conflated, so a nudge during a dial still ends the wait after it.
    private val retry = Channel<Unit>(Channel.CONFLATED)

    /** Ends a wait between dials, as something that was in the way may have gone: the app came back, or the network did. */
    fun retryNow() {
        retry.trySend(Unit)
    }

    /**
     * Talks to [dialer]'s agent until [stop]. It dials rarely once an agent has
     * been absent for a while, unless [quick], asked between dials, says someone
     * is waiting on it. With [boots], the guest may be booting: until its agent
     * first answers it's asked often, as the user waits for that answer.
     */
    fun start(dialer: AgentDialer, boots: Boolean = false, quick: () -> Boolean = { false }) {
        stop()
        job = scope.launch(Dispatchers.IO) {
            var backoff = minBackoffMs
            var downSince = now()
            var booting = boots
            while (isActive) {
                var s: AgentStream? = null
                try {
                    val (opened, hello) = dialer.open(Protocol.hello(kind, appVersion, features))
                    s = opened
                    val up = Link.Up(peerText(hello.optString("agent")), hello.optBoolean("storageBalloon"), Protocol.features(hello), connections.incrementAndGet())
                    val wanted = synchronized(gate) {
                        isActive.also {
                            if (it) {
                                stream = s
                                unsupported.clear()
                                _link.value = up
                                _answered.value = true
                            }
                        }
                    }
                    // stop() ran while this dialed: the stream is no one's.
                    if (!wanted) break
                    Log.i(TAG, "control stream up (agent ${up.agentVersion})")
                    backoff = minBackoffMs
                    booting = false
                    val keepalive = launch { keepalive(s) }
                    try {
                        readLoop(s, up.features)
                    } finally {
                        keepalive.cancel()
                        downSince = now()
                    }
                } catch (e: AgentException) {
                    Log.w(TAG, "agent refused the control stream: ${e.message}")
                    synchronized(gate) { if (isActive) _link.value = Link.Refused(peerText(e.message ?: "refused"), e.code) }
                    return@launch
                } catch (e: IOException) {
                    // Expected while the guest boots; the agent listens late.
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "control stream failed", e)
                } finally {
                    s?.let { runCatching { it.close() } }
                    synchronized(gate) {
                        if (stream === s) stream = null
                        // A cancelled job's cleanup mustn't touch the link its successor owns.
                        if (isActive) {
                            pending?.answer?.complete(Result.failure(IOException("control stream closed")))
                            if (_link.value is Link.Up) _link.value = Link.Down
                        }
                    }
                }
                val nudged = withTimeoutOrNull(backoff) { retry.receive() } != null
                backoff = if (nudged) minBackoffMs else nextBackoff(backoff, now() - downSince, quick(), booting, maxSlowBackoffMs)
            }
        }
    }

    @Volatile private var lastHeard = 0L

    /** A ping went out and nothing has come since. */
    @Volatile private var pinged = false

    /**
     * Pings a quiet agent and drops a stream that stays silent: vsock reads
     * have no timeout, so a hung guest would otherwise look connected forever.
     * Only an unanswered ping counts: after a deep sleep any agent has been quiet.
     */
    private suspend fun keepalive(s: AgentStream) {
        lastHeard = now()
        pinged = false
        while (true) {
            delay(keepaliveMs)
            val quiet = now() - lastHeard
            if (pinged && quiet >= keepaliveMs * KEEPALIVE_MISSES) {
                Log.w(TAG, "agent silent for ${quiet / 1000}s; reconnecting")
                runCatching { s.close() }
                return
            }
            // No id: whichever pong comes back only shows the agent is alive.
            if (quiet >= keepaliveMs) {
                pinged = true
                scope.launch(Dispatchers.IO) {
                    runCatching { synchronized(s) { Protocol.writeJson(s.output, JSONObject().put("type", Wire.TYPE_PING)) } }
                }
            }
        }
    }

    private fun readLoop(s: AgentStream, features: Map<String, Int>?) {
        while (true) {
            val line = Protocol.readLine(s.input)
            lastHeard = now()
            pinged = false
            // One message the app can't read mustn't drop the link (and reconnect in a loop).
            try {
                handle(s, JSONObject(line), features)
            } catch (e: Exception) {
                Log.w(TAG, "unreadable message from the agent: ${e.message}")
            }
        }
    }

    /** Runs [take] if [s] is still the channel's. Parse before it, as [stop] waits for it on the main thread. */
    private inline fun from(s: AgentStream, take: () -> Unit) = synchronized(gate) { if (stream === s) take() }

    private fun handle(s: AgentStream, msg: JSONObject, features: Map<String, Int>?) {
        val type = msg.optString("type")
        val p = pending
        when {
            // Read through the agent's features, so what it lacks stays hidden.
            type == Wire.TYPE_CONFIG -> GuestConfig.parse(msg, features).let { from(s) { _config.value = it } }

            // Pushed, and the answer to [refreshUpdates]; never a pending request's reply.
            type == Wire.TYPE_UPDATES -> Updates.parse(msg).let { from(s) { _updates.value = it } }

            type == Wire.TYPE_WAKE -> Wake.parse(msg).let { from(s) { _wake.value = it } }

            type == Wire.TYPE_PORT_LISTENERS -> PortListeners.parse(msg)?.let { from(s) { _portListeners.value = it } } ?: Log.w(TAG, "malformed $type push")

            type == Wire.TYPE_ERROR -> p?.takeIf { it.answers(msg) && !stray(msg) }?.answer?.complete(Result.failure(AgentException.of(msg)))
                ?: Log.w(TAG, "agent error: ${peerText(msg.optString("message"))}")

            p != null && type == p.type && p.answers(msg) -> p.answer.complete(Result.success(msg))

            // The late answer to a request that already timed out.
            msg.has("id") -> Log.w(TAG, "late answer: $type")

            // The keepalive's.
            type == Wire.TYPE_PONG -> {}

            else -> from(s) { _events.tryEmit(msg) }
        }
    }

    /**
     * Sends [req] and returns the agent's answer: a message of the request's
     * own type (pong for ping). Throws [AgentException] when the agent refused,
     * IOException when the stream is down or the answer doesn't come in time.
     */
    suspend fun call(req: JSONObject, timeoutMs: Long = 5_000): JSONObject = requests.withLock {
        val s = stream ?: throw IOException("the agent isn't connected")
        val type = req.getString("type")
        if (type in unsupported) throw AgentException("unknown request \"$type\" (an older agent)", Wire.CODE_UNKNOWN_REQUEST)
        val answer = CompletableDeferred<Result<JSONObject>>()
        val id = ++nextId
        req.put("id", id)
        pending = Pending(if (type == Wire.TYPE_PING) Wire.TYPE_PONG else type, id, answer)
        try {
            scope.launch(Dispatchers.IO) {
                runCatching { synchronized(s) { Protocol.writeJson(s.output, req) } }
                    .onFailure { answer.complete(Result.failure(it)) }
            }
            val result = withTimeoutOrNull(timeoutMs) { answer.await() } ?: throw IOException("$type: no answer in ${timeoutMs / 1000}s")
            if ((result.exceptionOrNull() as? AgentException)?.code == Wire.CODE_UNKNOWN_REQUEST) unsupported += type
            result.getOrThrow()
        } finally {
            pending = null
        }
    }

    /** [call] for a request with no fields; false when it failed. */
    suspend fun request(type: String, timeoutMs: Long = 5_000): Boolean = runSuspendCatching { call(JSONObject().put("type", type), timeoutMs) }
        .onFailure { Log.w(TAG, "$type: ${it.message}") }
        .isSuccess

    /** Asks for a fresh update state (the generations may have changed under it); it arrives in [updates]. */
    fun refreshUpdates() {
        val s = stream ?: return
        scope.launch(Dispatchers.IO) {
            runCatching { synchronized(s) { Protocol.writeJson(s.output, JSONObject().put("type", Wire.TYPE_UPDATES)) } }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        val left = synchronized(gate) {
            _link.value = Link.Down
            stream.also { stream = null }
        }
        left?.let { runCatching { it.close() } }
        pending?.answer?.complete(Result.failure(IOException("control stream closed")))
    }

    /**
     * Talks to [dialer]'s agent while the VM is [VmState.Running]. In any other
     * state, a reboot's Starting included, it stops and forgets what the last
     * boot's agent said: none of it is the next boot's. See [start] for [boots] and [quick].
     */
    fun follow(state: VmState, dialer: AgentDialer?, boots: Boolean = false, quick: () -> Boolean = { false }) {
        if (state == VmState.Running) {
            dialer?.let { start(it, boots, quick) }
        } else {
            stop()
            clear()
        }
    }

    /** Forgets what the last agent said, for a VM that stopped. */
    fun clear() {
        _answered.value = false
        _config.value = null
        _updates.value = null
        _wake.value = null
        _portListeners.value = null
    }

    internal companion object {
        private const val TAG = "ControlChannel"
        const val MIN_BACKOFF_MS = 250L
        const val MAX_BACKOFF_MS = 2_000L
        const val MAX_SLOW_BACKOFF_MS = 30_000L
        const val SLOW_AFTER_MS = 120_000L
        const val KEEPALIVE_MISSES = 3

        /**
         * The wait after [backoff] with the agent absent for [downForMs]. An agent
         * that hasn't come in [SLOW_AFTER_MS] isn't about to, so unless [quick] this
         * stops asking so often: virtmgr's time, or a radio's on a remote. Before
         * that, [booting] keeps the wait at its shortest.
         */
        internal fun nextBackoff(backoff: Long, downForMs: Long, quick: Boolean, booting: Boolean = false, maxSlowMs: Long = MAX_SLOW_BACKOFF_MS): Long {
            val cap = when {
                downForMs <= SLOW_AFTER_MS -> if (booting) MIN_BACKOFF_MS else MAX_BACKOFF_MS
                quick -> MAX_BACKOFF_MS
                else -> maxSlowMs
            }
            return (backoff * 2).coerceAtMost(cap)
        }
    }
}
