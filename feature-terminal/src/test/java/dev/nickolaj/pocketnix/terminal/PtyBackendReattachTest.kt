package dev.nickolaj.pocketnix.terminal

import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.agent.FakeAgent
import dev.nickolaj.pocketnix.agent.Frames
import dev.nickolaj.pocketnix.agent.Protocol
import dev.nickolaj.pocketnix.agent.Refusal
import dev.nickolaj.pocketnix.agent.Wire
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Only an agent that keeps sessions through a lost link is told of a close, and gets a dropped tab's session back. */
class PtyBackendReattachTest {
    private val agents = mutableListOf<FakeAgent>()

    /** The frame types the agent read, once its stream ended. */
    private val read = Collections.synchronizedList(mutableListOf<Int>())
    private val streamEnded = CountDownLatch(1)
    private val opened = CountDownLatch(1)

    @After
    fun tearDown() = agents.forEach { it.close() }

    private fun agent(
        features: Map<String, Int>? = Protocol.FEATURES,
        answer: Map<String, Any> = mapOf("tab" to "kept"),
        output: String = "",
        opened: CountDownLatch = this.opened,
        refuse: (JSONObject) -> Refusal? = { null }
    ) = FakeAgent(features = features, refuse = refuse, answer = { answer }) { c ->
        opened.countDown()
        try {
            if (output.isNotEmpty()) Frames.write(c.output, Frames.DATA, output.toByteArray())
            while (true) read += (Frames.read(c.input) ?: break).type
        } finally {
            streamEnded.countDown()
        }
    }.also { agents += it }

    private val olderAgent = Protocol.FEATURES + (Wire.FEATURE_TERMINAL to Wire.TERMINAL_REATTACH_VERSION - 1)

    private class Exit : TerminalBackend.Sink {
        val done = CountDownLatch(1)
        val output = CountDownLatch(1)

        @Volatile var reason: String? = null

        override fun onOutput(data: ByteArray, offset: Int, count: Int): Boolean {
            output.countDown()
            return true
        }

        override fun onExit(status: Int?, reason: String?) {
            this.reason = reason
            done.countDown()
        }
    }

    private fun started(
        agent: FakeAgent,
        backend: PtyBackend = PtyBackend(agent.dialer, "shell", "test"),
        opened: CountDownLatch = this.opened
    ): Pair<PtyBackend, Exit> {
        val exit = Exit()
        backend.start(80, 24, 1, 1, exit)
        assertTrue(opened.await(5, TimeUnit.SECONDS))
        return backend to exit
    }

    private fun ended(exit: Exit) {
        assertTrue(exit.done.await(5, TimeUnit.SECONDS))
        assertTrue(streamEnded.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun aCloseTellsAnAgentThatKeepsSessions() {
        val (backend, exit) = started(agent())
        backend.close()
        ended(exit)
        assertTrue("$read", Frames.CLOSE in read)
        assertFalse(backend.resumable)
    }

    @Test
    fun aCloseToAnOlderAgentIsTheStreamsEndAlone() {
        val (backend, exit) = started(agent(features = olderAgent))
        backend.close()
        ended(exit)
        assertFalse("$read", Frames.CLOSE in read)
    }

    @Test
    fun aLostLinkLeavesTheSessionToReattach() {
        val (backend, exit) = started(agent())
        backend.disconnect()
        ended(exit)
        assertEquals(PtyBackend.CONNECTION_LOST, exit.reason)
        assertFalse("$read", Frames.CLOSE in read)
        assertTrue(backend.resumable)
        assertEquals("kept", backend.agentTab)
    }

    @Test
    fun anOlderAgentsLostLinkLeavesNothingToReattach() {
        for (features in listOf(olderAgent, null)) {
            val opened = CountDownLatch(1)
            val (backend, exit) = started(agent(features = features, opened = opened), opened = opened)
            backend.disconnect()
            assertTrue(exit.done.await(5, TimeUnit.SECONDS))
            assertEquals(PtyBackend.CONNECTION_LOST, exit.reason)
            assertFalse("features $features", backend.resumable)
        }
    }

    @Test
    fun aReattachCountsOnFromTheAgentsOffset() {
        val agent = agent(answer = mapOf("tab" to "kept", "offset" to 100L), output = "hello")
        val (backend, exit) = started(agent, PtyBackend(agent.dialer, "shell", "test", reattach = "kept", offset = 40))
        assertTrue(exit.output.await(5, TimeUnit.SECONDS))
        assertEquals(105L, backend.received)
        backend.close()
    }

    @Test
    fun aSessionTheAgentNoLongerHasEndsTheTab() {
        val hellos = Collections.synchronizedList(mutableListOf<JSONObject>())
        val agent = agent { hello ->
            hellos += hello
            Refusal("no session", Wire.CODE_NOT_FOUND)
        }
        val backend = PtyBackend(agent.dialer, "shell", "test", reattach = "kept", offset = 40)
        val exit = Exit()
        backend.start(80, 24, 1, 1, exit)
        assertTrue(exit.done.await(5, TimeUnit.SECONDS))
        assertEquals(PtyBackend.SESSION_GONE, exit.reason)
        assertFalse(backend.resumable)
        val hello = hellos.single()
        assertEquals("kept", hello.getString("tab"))
        assertEquals(40L, hello.getLong("offset"))
    }

    @Test
    fun anAgentAnsweringAReattachWithAnotherSessionEndsTheTabAndThatSession() {
        val agent = agent(answer = mapOf("tab" to "fresh"))
        val (backend, exit) = started(agent, PtyBackend(agent.dialer, "shell", "test", reattach = "kept"))
        ended(exit)
        assertEquals(PtyBackend.SESSION_GONE, exit.reason)
        assertFalse(backend.resumable)
        assertTrue("$read", Frames.CLOSE in read)
    }

    @Test
    fun aReattachThatCantBeMadeKeepsTheSessionsId() {
        val refusing = agent { Refusal("busy", Wire.CODE_BUSY) }
        for (dialer in listOf(AgentDialer { throw IOException("unreachable") }, refusing.dialer)) {
            val backend = PtyBackend(dialer, "shell", "test", reattach = "kept")
            val exit = Exit()
            backend.start(80, 24, 1, 1, exit)
            assertTrue(exit.done.await(5, TimeUnit.SECONDS))
            assertTrue("${exit.reason}", backend.resumable)
            assertEquals("kept", backend.agentTab)
        }
    }

    @Test
    fun closingALostTabEndsItsKeptSession() {
        val hellos = Collections.synchronizedList(mutableListOf<JSONObject>())
        val told = CountDownLatch(1)
        val agent = FakeAgent(answer = { mapOf("tab" to "kept") }) { c ->
            hellos += c.hello
            opened.countDown()
            while (true) {
                if ((Frames.read(c.input) ?: break).type == Frames.CLOSE) {
                    told.countDown()
                    break
                }
            }
        }.also { agents += it }
        val (backend, exit) = started(agent)
        backend.disconnect()
        assertTrue(exit.done.await(5, TimeUnit.SECONDS))
        // As the model's own end does: the tab stays, to reopen.
        backend.close()
        backend.discard()
        assertTrue(told.await(5, TimeUnit.SECONDS))
        assertEquals("kept", hellos.single { it.has("tab") }.getString("tab"))
        assertEquals(2, agent.connections.get())
    }
}
