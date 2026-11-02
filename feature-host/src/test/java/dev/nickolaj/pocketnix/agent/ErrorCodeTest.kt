package dev.nickolaj.pocketnix.agent

import dev.nickolaj.pocketnix.host.HostStateSync
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/** The app reacts to an agent's error codes, and to an older agent's messages the same way. */
@RunWith(Parameterized::class)
class ErrorCodeTest(private val codes: Boolean) {
    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "codes={0}")
        fun modes() = listOf(true, false)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val agents = mutableListOf<FakeAgent>()

    @After
    fun tearDown() {
        scope.cancel()
        agents.forEach { it.close() }
    }

    private fun agent(refuse: (JSONObject) -> Refusal? = { null }, serve: (FakeConn) -> Unit = {}) = FakeAgent(codes, refuse, serve = serve).also { agents += it }

    private fun control(a: FakeAgent) = ControlChannel(scope, "test").also {
        it.start(a.dialer)
        runBlocking { withTimeout(5_000) { it.link.first { l -> l is ControlChannel.Link.Up } } }
    }

    @Test
    fun anOperationsErrorCarriesItsCodeUntilItClears() {
        val failed = JSONObject().put("type", Wire.TYPE_UPDATES).put("op", 1).put("error", "would build on the phone: hello")
        if (codes) failed.put("errorCode", Wire.CODE_NEEDS_BUILDS)
        val a = agent { c ->
            c.send(failed)
            // The next push waits for the first to be read, as a state flow keeps only the latest.
            val next = c.readJson()!!
            c.send(JSONObject().put("type", Wire.TYPE_PONG).put("id", next.getInt("id")))
            c.send(JSONObject().put("type", Wire.TYPE_UPDATES).put("op", 2))
            c.readJson()
        }
        val ch = control(a)
        runBlocking {
            withTimeout(5_000) {
                val first = ch.updates.first { it?.op == 1 }!!
                assertEquals("would build on the phone: hello", first.error)
                assertEquals(if (codes) Wire.CODE_NEEDS_BUILDS else null, first.errorCode)
                ch.call(JSONObject().put("type", Wire.TYPE_PING))
                val next = ch.updates.first { it?.op == 2 }!!
                assertNull(next.error)
                assertNull(next.errorCode)
            }
        }
    }

    @Test
    fun anUnknownRequestIsNotSentAgain() {
        val asked = AtomicInteger()
        val a = agent { c ->
            while (true) {
                val req = c.readJson() ?: break
                asked.incrementAndGet()
                c.sendError("unknown request \"${req.getString("type")}\"", Wire.CODE_UNKNOWN_REQUEST, req.getInt("id"))
            }
        }
        val ch = control(a)
        runBlocking {
            repeat(2) {
                val e = runCatching { ch.call(JSONObject().put("type", "new-thing")) }.exceptionOrNull() as AgentException
                assertEquals(Wire.CODE_UNKNOWN_REQUEST, e.code)
            }
        }
        assertEquals(1, asked.get())
    }

    @Test
    fun anUnknownStreamIsCoded() {
        val a = agent(refuse = { Refusal("unknown stream \"${it.optString("stream")}\"", Wire.CODE_UNKNOWN_STREAM) })
        val e = runCatching { a.dialer.open(Protocol.hello("new-stream", "test")) }.exceptionOrNull() as AgentException
        assertEquals(Wire.CODE_UNKNOWN_STREAM, e.code)
    }

    @Test
    fun rangedFilesFromAnAgentWithoutThemAreNull() {
        val a = agent(refuse = { Refusal("unknown file operation \"${it.optString("op")}\"", Wire.CODE_UNKNOWN_OP) })
        assertNull(GuestFiles(a.dialer, "test").openRanged("notes.txt", "r"))
    }

    @Test
    fun aRefusedHostStateValueDoesNotSilenceHostState() {
        val got = LinkedBlockingQueue<JSONObject>()
        val a = agent { c ->
            var first = true
            while (true) {
                val req = c.readJson() ?: break
                if (req.optString("type") != Wire.TYPE_HOST_STATE) continue
                got.put(req.getJSONObject("host"))
                if (first) {
                    c.sendError("\"Mars/Olympus\" is not a tz database id", Wire.CODE_INVALID, req.getInt("id"))
                } else {
                    c.send(JSONObject().put("type", Wire.TYPE_HOST_STATE).put("id", req.getInt("id")))
                }
                first = false
            }
        }
        val home = HostState("Mars/Olympus", online = true, metered = false, charging = true, batteryLow = false, powerSave = false)
        val state = MutableStateFlow<HostState?>(home)
        val ch = control(a)
        scope.launch { HostStateSync(ch, state, debounceMs = 50).run() }
        assertNotNull(got.poll(5, TimeUnit.SECONDS))
        state.value = home.copy(timeZone = "Europe/Copenhagen")
        assertEquals("Europe/Copenhagen", got.poll(5, TimeUnit.SECONDS)?.getString("timeZone"))
    }
}
