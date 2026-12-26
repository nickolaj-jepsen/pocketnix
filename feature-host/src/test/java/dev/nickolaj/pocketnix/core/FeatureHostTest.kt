package dev.nickolaj.pocketnix.core

import android.content.Context
import android.content.ContextWrapper
import android.view.KeyEvent
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.FakeAgent
import dev.nickolaj.pocketnix.agent.FakeConn
import dev.nickolaj.pocketnix.agent.HostState
import dev.nickolaj.pocketnix.agent.Refusal
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.host.HostFeature
import dev.nickolaj.pocketnix.host.HostStateSource
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** [Features] runs its features against a FakeAgent's control link. */
class FeatureHostTest {
    private val failures = LinkedBlockingQueue<Throwable>()

    // The host's thread, the main thread's stand-in.
    private val thread = Executors.newSingleThreadExecutor()
    private val scope = CoroutineScope(SupervisorJob() + thread.asCoroutineDispatcher() + CoroutineExceptionHandler { _, e -> failures.put(e) })
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val agents = mutableListOf<FakeAgent>()
    private val running = MutableStateFlow(true)

    @After
    fun tearDown() {
        scope.cancel()
        io.cancel()
        agents.forEach { it.close() }
        thread.shutdownNow()
    }

    /** Records what the host does to it; its attach scope runs one job until cancelled. */
    private class Recording(
        override val id: String,
        override val events: Map<String, (JSONObject) -> Unit> = emptyMap(),
        private val failAttach: Throwable? = null
    ) : Feature {
        val log = LinkedBlockingQueue<String>()
        private var work: Job? = null

        override fun attach(host: FeatureHost, scope: CoroutineScope) {
            log.put("attach")
            work = scope.launch { awaitCancellation() }
            failAttach?.let { throw it }
        }

        override fun detach(closeWindows: Boolean) {
            log.put("detach closeWindows=$closeWindows work=${if (work?.isCancelled == true) "cancelled" else "running"}")
        }

        fun next(): String? = log.poll(5, TimeUnit.SECONDS)
    }

    /** An agent that answers every request, sends [pushes] on each control stream, and drops one on [drop]. */
    private inner class Agent(pushes: List<JSONObject> = emptyList()) {
        @Volatile var refusing = false
        private val conns = LinkedBlockingQueue<FakeConn>()
        val hostStates = LinkedBlockingQueue<JSONObject>()
        val fake = FakeAgent(refuse = { if (refusing) Refusal("the guest is going down", Wire.CODE_UNAVAILABLE) else null }) { c ->
            conns.put(c)
            pushes.forEach(c::send)
            while (true) {
                val req = c.readJson() ?: break
                val type = req.optString("type")
                if (type == Wire.TYPE_HOST_STATE) hostStates.put(req.getJSONObject("host"))
                if (req.has("id")) c.send(JSONObject().put("type", type).put("id", req.getInt("id")))
            }
        }.also { agents += it }

        /** Closes the oldest open control stream. */
        fun drop() = conns.poll(5, TimeUnit.SECONDS)!!.input.close()
    }

    private object DefaultKnobs : KnobValues {
        override fun <T : Any> get(knob: Knob<T>): T = knob.default
        override fun <T : Any> set(knob: Knob<T>, value: T) {}
        override fun <T : Any> flow(knob: Knob<T>): StateFlow<T> = MutableStateFlow(knob.default)
    }

    private fun host(agent: Agent, features: List<Feature>, unhandled: (JSONObject) -> Unit = {}): Features {
        val control = ControlChannel(io, "test")
        val host = Features(
            scope,
            features,
            control,
            { agent.fake.dialer },
            running,
            MutableStateFlow(EngineCapabilities.REMOTE),
            MutableStateFlow(GuestRecord.Local("test", "avf")),
            AppInfo("0.0.0", debug = true),
            DefaultKnobs,
            MutableStateFlow(false),
            unhandled
        )
        // The host's collectors subscribe before the agent can push.
        runBlocking { scope.launch {}.join() }
        control.start(agent.fake.dialer)
        return host
    }

    /** An application as [PocketnixApp][dev.nickolaj.pocketnix.PocketnixApp] is: the features' host. */
    private class App(host: FeatureHost) :
        ContextWrapper(null),
        FeatureHost by host

    private class FakeShell(keys: KeyTaker = KeyTaker { _, _, _ -> false }) :
        Shell,
        KeyTaker by keys {
        var disposals = 0

        override fun dispose() {
            disposals++
        }
    }

    private class Absent : Feature {
        override val id = "absent"
        override fun attach(host: FeatureHost, scope: CoroutineScope) {}
        override fun detach(closeWindows: Boolean) {}
    }

    @Test
    fun aWindowsKeysAreOfferedToTheMainScreensShell() {
        val host = host(Agent(), emptyList())
        val app = App(host)
        val window = WindowKey("test", WindowKind.WINDOW, "i-1/4")
        val e = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_M)
        val released = mutableListOf<KeyEvent>()
        assertFalse("without a main screen", app.shellKey(e, window, released::add))
        host.newShell {
            FakeShell { key, of, release ->
                release(key)
                of == window
            }
        }
        assertTrue(app.shellKey(e, window, released::add))
        assertSame("the window gets the releases", e, released.single())
        host.newShell { FakeShell { _, _, _ -> false } }
        assertFalse(app.shellKey(e, window, released::add))
        host.newShell { FakeShell { _, _, _ -> error("the shell failed") } }
        assertFalse("the key is the window's", app.shellKey(e, window, released::add))
    }

    /** Android can make the next main activity before it destroys the last one. */
    @Test
    fun aNewShellEndsAnOlderOneAndOutlivesIt() {
        val host = host(Agent(), emptyList())
        val older = host.newShell { FakeShell() }
        val newer = host.newShell {
            assertEquals("the pages are free by the time it's made", 1, older.disposals)
            FakeShell()
        }
        host.endShell(older)
        assertSame(newer, host.shell)
        assertEquals(0, newer.disposals)
        host.endShell(newer)
        assertNull(host.shell)
        assertEquals(1, newer.disposals)
    }

    @Test
    fun aContextFindsItsFeatureThroughTheApplication() {
        val f = Recording("one")
        val app = App(host(Agent(), listOf(f)))
        val activity = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = app
        }
        assertSame(f, activity.requireFeature<Recording>())
        assertThrows(IllegalStateException::class.java) { activity.requireFeature<Absent>() }
    }

    @Test
    fun attachesOnEveryLinkAndDetachesWhenItDropsOrTheGuestStops() {
        val agent = Agent()
        val f = Recording("one")
        host(agent, listOf(f))
        assertEquals("attach", f.next())
        agent.drop()
        assertEquals("detach closeWindows=false work=cancelled", f.next())
        assertEquals("attach", f.next())
        running.value = false
        assertEquals("detach closeWindows=true work=cancelled", f.next())
    }

    @Test
    fun aGuestThatStopsAfterItsLinkDroppedClosesWindows() {
        val agent = Agent()
        val f = Recording("one")
        host(agent, listOf(f))
        assertEquals("attach", f.next())
        agent.refusing = true
        agent.drop()
        assertEquals("detach closeWindows=false work=cancelled", f.next())
        running.value = false
        assertEquals("detach closeWindows=true work=cancelled", f.next())
    }

    @Test
    fun aPushReachesTheFeatureThatHandlesIt() {
        val agent = Agent(
            listOf(
                JSONObject().put("type", "boom"),
                JSONObject().put("type", "test-push").put("n", 7),
                JSONObject().put("type", "stray")
            )
        )
        val got = LinkedBlockingQueue<Int>()
        val strays = LinkedBlockingQueue<String>()
        val a = Recording("a", mapOf("test-push" to { ev -> got.put(ev.getInt("n")) }, "boom" to { _ -> error("handler fails") }))
        val b = Recording("b", mapOf("other" to { _ -> got.put(-1) }))
        host(agent, listOf(a, b)) { strays.put(it.getString("type")) }
        assertEquals(7, got.poll(5, TimeUnit.SECONDS))
        assertEquals("stray", strays.poll(5, TimeUnit.SECONDS))
        assertEquals(null, got.poll(100, TimeUnit.MILLISECONDS))
        assertTrue("host failures: $failures", failures.isEmpty())
    }

    @Test
    fun aFeatureThatThrowsInAttachIsContained() {
        val agent = Agent()
        val bad = Recording("bad", failAttach = IllegalStateException("attach fails"))
        val good = Recording("good")
        host(agent, listOf(bad, good))
        assertEquals("attach", good.next())
        assertEquals("attach", bad.next())
        assertEquals("detach closeWindows=false work=cancelled", bad.next())
        // The host still follows the link: the next one attaches both again.
        agent.drop()
        assertEquals("detach closeWindows=false work=cancelled", good.next())
        assertEquals("attach", good.next())
        assertTrue(generateSequence { bad.next() }.any { it == "attach" })
        assertTrue(scope.isActive)
        assertTrue("host failures: $failures", failures.isEmpty())
    }

    /** A class R8 removed, or a native library that's missing, is an Error in a feature's code. */
    @Test
    fun anErrorInAFeatureIsContainedToo() {
        val got = LinkedBlockingQueue<Int>()
        val agent = Agent(listOf(JSONObject().put("type", "boom"), JSONObject().put("type", "test-push").put("n", 7)))
        val bad = Recording("bad", mapOf("boom" to { _ -> throw NoClassDefFoundError("handler") }), failAttach = UnsatisfiedLinkError("attach"))
        val good = Recording("good", mapOf("test-push" to { ev -> got.put(ev.getInt("n")) }))
        host(agent, listOf(bad, good))
        assertEquals("attach", good.next())
        assertEquals(7, got.poll(5, TimeUnit.SECONDS))
        assertTrue("host failures: $failures", failures.isEmpty())
    }

    /** Holds the host's thread, as a busy main thread does, across [drop]ping the stream and the agent's reconnect. */
    private fun reconnectUnseen(agent: Agent, host: Features) {
        runBlocking(scope.coroutineContext[ContinuationInterceptor]!!) {
            agent.drop()
            val deadline = System.currentTimeMillis() + 5_000
            while (agent.fake.connections.get() < 2 || host.control.link.value !is ControlChannel.Link.Up) {
                check(System.currentTimeMillis() < deadline) { "timed out waiting for the reconnect" }
                Thread.sleep(10)
            }
        }
    }

    @Test
    fun aReconnectTheHostNeverSawStillDetachesAndAttaches() {
        val agent = Agent()
        val f = Recording("one")
        val host = host(agent, listOf(f))
        assertEquals("attach", f.next())
        reconnectUnseen(agent, host)
        assertEquals("detach closeWindows=false work=cancelled", f.next())
        assertEquals("attach", f.next())
    }

    /** The phone's state, which a test sets; [log] records start and stop. */
    private class FakeSource(private val now: HostState) : HostStateSource {
        private val _state = MutableStateFlow<HostState?>(null)
        override val state: StateFlow<HostState?> = _state.asStateFlow()
        val log = LinkedBlockingQueue<String>()

        override fun start() {
            _state.value = now
            log.put("start")
        }

        override fun stop() {
            _state.value = null
            log.put("stop")
        }
    }

    @Test
    fun hostStateIsSentOnAttach() {
        val agent = Agent()
        val source = FakeSource(HostState("Europe/Copenhagen", online = true, metered = false, charging = true, batteryLow = false, powerSave = false))
        host(agent, listOf(HostFeature(source, debounceMs = 50)))
        assertEquals("start", source.log.poll(5, TimeUnit.SECONDS))
        assertEquals("Europe/Copenhagen", agent.hostStates.poll(5, TimeUnit.SECONDS)?.getString("timeZone"))
        agent.drop()
        assertEquals("stop", source.log.poll(5, TimeUnit.SECONDS))
        assertEquals("start", source.log.poll(5, TimeUnit.SECONDS))
        assertNotNull("sent again on the next link", agent.hostStates.poll(5, TimeUnit.SECONDS))
    }

    @Test
    fun hostStateIsSentAgainAfterAReconnectTheHostNeverSaw() {
        val agent = Agent()
        val source = FakeSource(HostState("Europe/Copenhagen", online = true, metered = false, charging = true, batteryLow = false, powerSave = false))
        val host = host(agent, listOf(HostFeature(source, debounceMs = 50)))
        assertNotNull("sent on the first link", agent.hostStates.poll(5, TimeUnit.SECONDS))
        reconnectUnseen(agent, host)
        assertNotNull("the new stream's agent has none", agent.hostStates.poll(5, TimeUnit.SECONDS))
    }
}
