package dev.nickolaj.pocketnix.core

import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.agent.ControlChannel
import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

/**
 * Runs features in a [Features] host against an agent: [start] connects
 * [control] to it, and [running] false stops the guest. The host runs on a
 * thread of its own, the main thread's stand-in; [failures] collects what
 * escaped its coroutines.
 */
class FeatureHarness : Closeable {
    val failures = LinkedBlockingQueue<Throwable>()
    private val thread = Executors.newSingleThreadExecutor()
    private val dispatcher = thread.asCoroutineDispatcher()
    val scope = CoroutineScope(SupervisorJob() + dispatcher + CoroutineExceptionHandler { _, e -> failures.put(e) })
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val control = ControlChannel(io, "test")
    val running = MutableStateFlow(true)
    private val detachSeen = DetachSeen()

    /** Hosts [features] for [guest] on an engine with [capabilities] and connects to [dialer]'s agent; pushes no feature takes go to [unhandled]. */
    fun start(
        dialer: AgentDialer,
        features: List<Feature>,
        capabilities: EngineCapabilities = EngineCapabilities.REMOTE,
        guest: StateFlow<GuestRecord> = MutableStateFlow(GuestRecord.Local("test", "avf")),
        unhandled: (JSONObject) -> Unit = {}
    ): Features {
        val host = Features(
            scope,
            listOf(detachSeen) + features,
            control,
            { dialer.takeIf { running.value } },
            running,
            MutableStateFlow(capabilities),
            guest,
            AppInfo("0.0.0", debug = true),
            DefaultKnobs,
            MutableStateFlow(false),
            unhandled
        )
        // The host's collectors subscribe before the agent can push.
        onHost {}
        control.start(dialer)
        return host
    }

    /** Runs [block] on the host's thread. */
    fun <T> onHost(block: suspend () -> T): T = runBlocking { withContext(dispatcher) { block() } }

    /** Waits until [condition] holds on the host's thread; throws naming [what] after [TIMEOUT_MS]. */
    fun awaitTrue(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        while (!onHost { condition() }) {
            check(System.currentTimeMillis() < deadline) { "timed out waiting for $what" }
            Thread.sleep(POLL_MS)
        }
    }

    /** Stops the guest and waits until every attached feature has detached; setting [running] alone returns before that. */
    fun stopGuest() {
        running.value = false
        awaitTrue("the features' detach") { !detachSeen.attached }
    }

    /** Waits until [control]'s link is up. */
    fun awaitUp(): ControlChannel.Link.Up = runBlocking { withTimeout(TIMEOUT_MS) { control.link.first { it is ControlChannel.Link.Up } as ControlChannel.Link.Up } }

    override fun close() {
        control.stop()
        scope.cancel()
        io.cancel()
        thread.shutdownNow()
    }

    /** First in the list, so the host detaches it last. */
    private class DetachSeen : Feature {
        override val id = "detach-seen"

        @Volatile var attached = false

        override fun attach(host: FeatureHost, scope: CoroutineScope) {
            attached = true
        }

        override fun detach(closeWindows: Boolean) {
            attached = false
        }
    }

    companion object {
        const val TIMEOUT_MS = 5_000L
        private const val POLL_MS = 10L
    }

    /** Every knob at its default. */
    object DefaultKnobs : KnobValues {
        override fun <T : Any> get(knob: Knob<T>): T = knob.default
        override fun <T : Any> set(knob: Knob<T>, value: T) {}
        override fun <T : Any> flow(knob: Knob<T>): StateFlow<T> = MutableStateFlow(knob.default)
    }
}
