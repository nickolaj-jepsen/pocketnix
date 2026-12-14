package dev.nickolaj.pocketnix.terminal

import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.agent.FakeAgent
import dev.nickolaj.pocketnix.agent.Frames
import dev.nickolaj.pocketnix.agent.Protocol
import dev.nickolaj.pocketnix.agent.Refusal
import dev.nickolaj.pocketnix.agent.Wire
import java.io.ByteArrayOutputStream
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
        private val shown = ByteArrayOutputStream()

        @Volatile var reason: String? = null

        /** Every byte delivered, as a string of ISO-8859-1 chars. */
        fun shown(): String = synchronized(shown) { shown.toString(Charsets.ISO_8859_1.name()) }

        override fun onOutput(data: ByteArray, offset: Int, count: Int): Boolean {
            synchronized(shown) { shown.write(data, offset, count) }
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
    fun aReplayFromAnotherOffsetStartsTheTerminalOverOutsideACharacter() {
        // The agent's ring dropped bytes: its replay starts at 100, past what was asked, on an é's continuation byte.
        val agent = FakeAgent(answer = { mapOf("tab" to "kept", "offset" to 100L) }) { c ->
            Frames.write(c.output, Frames.DATA, byteArrayOf(0xa9.toByte()) + "hello".toByteArray())
            while (Frames.read(c.input) != null) Unit
        }.also { agents += it }
        val backend = PtyBackend(agent.dialer, "shell", "test", reattach = "kept", offset = 40)
        val exit = Exit()
        backend.start(80, 24, 1, 1, exit)
        awaitUntil("the replay") { exit.shown().endsWith("hello") }
        assertEquals("the offset counts every byte the agent sent", 106L, backend.received)
        // RIS, then ED 3, then the replay from its first whole character.
        assertEquals("\u001bc\u001b[3Jhello", exit.shown())
        backend.close()
    }

    @Test
    fun aReattachWhoseDialFailsKeepsItsOffsetForTheNext() {
        val backend = PtyBackend(AgentDialer { throw IOException("unreachable") }, "shell", "test", reattach = "kept", offset = 40)
        val exit = Exit()
        backend.start(80, 24, 1, 1, exit)
        assertTrue(exit.done.await(5, TimeUnit.SECONDS))
        assertTrue(backend.resumable)
        assertEquals(40L, backend.received)
    }

    private fun awaitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < deadline) { "no $what" }
            Thread.sleep(5)
        }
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

    @Test
    fun aReattachTheAgentRefusesAsInvalidLeavesNothingToReattach() {
        val agent = agent { Refusal("offset past the end", Wire.CODE_INVALID) }
        val backend = PtyBackend(agent.dialer, "shell", "test", reattach = "kept", offset = 40)
        val exit = Exit()
        backend.start(80, 24, 1, 1, exit)
        assertTrue(exit.done.await(5, TimeUnit.SECONDS))
        assertFalse(backend.resumable)
    }

    @Test
    fun aKeptSessionsCloseDoesNotWaitOnAnAgentThatNeverEndsTheStream() {
        val closed = CountDownLatch(1)
        val agent = FakeAgent(answer = { mapOf("tab" to "kept") }) { c ->
            while (true) if ((Frames.read(c.input) ?: break).type == Frames.CLOSE) break
            closed.countDown()
            // Holds the stream open: the agent's end of it never comes.
            Thread.sleep(30_000)
        }.also { agents += it }
        val started = System.nanoTime()
        assertTrue(PtyBackend.closeKept(agent.dialer, "test", "kept", 0, limitMs = 200))
        assertTrue(closed.await(5, TimeUnit.SECONDS))
        assertTrue("took ${(System.nanoTime() - started) / 1_000_000} ms", System.nanoTime() - started < 10_000_000_000L)
    }

    @Test
    fun aCloseTheAgentCouldNotBeReachedForIsNotDelivered() {
        assertFalse(PtyBackend.closeKept(AgentDialer { throw IOException("unreachable") }, "test", "kept", 0))
        val busy = agent { Refusal("busy", Wire.CODE_BUSY) }
        assertFalse(PtyBackend.closeKept(busy.dialer, "test", "kept", 0))
        val gone = agent { Refusal("no session", Wire.CODE_NOT_FOUND) }
        assertTrue("a session already gone has nothing to close", PtyBackend.closeKept(gone.dialer, "test", "kept", 0))
    }

    @Test
    fun aCloseToAnAgentThatCantKeepSessionsSendsItNothing() {
        val agent = agent(features = olderAgent)
        assertTrue(PtyBackend.closeKept(agent.dialer, "test", "kept", 0))
        assertTrue(streamEnded.await(5, TimeUnit.SECONDS))
        assertFalse("$read", Frames.CLOSE in read)
    }

    @Test
    fun aCloseAnsweredWithAnotherSessionEndsThatSession() {
        val agent = agent(answer = mapOf("tab" to "fresh"))
        assertTrue(PtyBackend.closeKept(agent.dialer, "test", "kept", 0))
        assertTrue(streamEnded.await(5, TimeUnit.SECONDS))
        assertTrue("$read", Frames.CLOSE in read)
    }
}
