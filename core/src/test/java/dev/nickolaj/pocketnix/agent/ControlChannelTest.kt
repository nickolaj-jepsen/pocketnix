package dev.nickolaj.pocketnix.agent

import dev.nickolaj.pocketnix.core.VmState
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.SequenceInputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ControlChannelTest {
    @Test
    fun anAbsentAgentIsAskedAfterLessOftenUnlessSomeoneIsWaiting() {
        val long = ControlChannel.SLOW_AFTER_MS + 1
        assertEquals("a boot may be under way", ControlChannel.MAX_BACKOFF_MS, ControlChannel.nextBackoff(ControlChannel.MAX_BACKOFF_MS, 0, quick = false))
        assertEquals(ControlChannel.MAX_SLOW_BACKOFF_MS, ControlChannel.nextBackoff(ControlChannel.MAX_SLOW_BACKOFF_MS, long, quick = false))
        assertEquals(ControlChannel.MAX_BACKOFF_MS, ControlChannel.nextBackoff(ControlChannel.MAX_BACKOFF_MS, long, quick = true))
    }

    @Test
    fun theLongestWaitIsTheChannelsOwn() {
        val long = ControlChannel.SLOW_AFTER_MS + 1
        val cap = 10 * ControlChannel.MAX_SLOW_BACKOFF_MS
        assertEquals(cap, ControlChannel.nextBackoff(cap, long, quick = false, maxSlowMs = cap))
        assertEquals("not at first", ControlChannel.MAX_BACKOFF_MS, ControlChannel.nextBackoff(cap, 0, quick = false, maxSlowMs = cap))
    }

    /** With the default's, the waits would go on doubling, and a few of them take longer than this waits. */
    @Test
    fun aLongAbsentAgentIsWaitedForNoLongerThanTheChannelsOwnLimit() {
        val dials = AtomicInteger()
        val clock = AtomicLong()
        val channel = ControlChannel(scope, "test", minBackoffMs = 1, now = { clock.addAndGet(ControlChannel.SLOW_AFTER_MS + 1) }, maxSlowBackoffMs = 1)
        channel.start({
            dials.incrementAndGet()
            throw IOException("down")
        })
        val deadline = System.currentTimeMillis() + 5_000
        while (dials.get() < 50 && System.currentTimeMillis() < deadline) Thread.sleep(5)
        channel.stop()
        assertTrue("${dials.get()} dials", dials.get() >= 50)
    }

    @Test
    fun aBootingGuestIsAskedOftenUntilItTakesTooLong() {
        val min = ControlChannel.MIN_BACKOFF_MS
        assertEquals(min, ControlChannel.nextBackoff(min, ControlChannel.SLOW_AFTER_MS, quick = false, booting = true))
        assertTrue(ControlChannel.nextBackoff(min, ControlChannel.SLOW_AFTER_MS + 1, quick = false, booting = true) > min)
        assertTrue("an agent that went away", ControlChannel.nextBackoff(min, 0, quick = false) > min)
    }

    /** The dials of a guest that never answers, in [ms]. */
    private fun dialsIn(ms: Long, boots: Boolean): Int {
        val dials = AtomicInteger()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val channel = ControlChannel(scope, "test")
            channel.follow(
                VmState.Running,
                {
                    dials.incrementAndGet()
                    throw IOException("down")
                },
                boots
            )
            Thread.sleep(ms)
            channel.stop()
            return dials.get()
        } finally {
            scope.cancel()
        }
    }

    /** Doubling waits dial at 0, 0.25, 0.75, 1.75 and 3.75 s. */
    @Test
    fun onlyABootingGuestIsDialledWithoutBackingOff() {
        assertTrue(dialsIn(3_000, boots = true) > 5)
        assertTrue(dialsIn(3_000, boots = false) <= 4)
    }

    /** A nudge has nowhere to wait during a dial unless it's kept: with a long backoff it would be lost. */
    @Test
    fun aNudgeDuringADialEndsTheWaitAfterIt() {
        val dials = AtomicInteger()
        val dialing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val dialer = AgentDialer {
            if (dials.incrementAndGet() == 1) {
                dialing.countDown()
                release.await()
            }
            throw IOException("down")
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val channel = ControlChannel(scope, "test", minBackoffMs = 3_600_000L)
            channel.start(dialer)
            assertTrue(dialing.await(5, TimeUnit.SECONDS))
            channel.retryNow()
            release.countDown()
            val deadline = System.currentTimeMillis() + 5_000
            while (dials.get() < 2 && System.currentTimeMillis() < deadline) Thread.sleep(5)
            assertEquals(2, dials.get())
            channel.stop()
        } finally {
            scope.cancel()
        }
    }

    /** The app coming back, or the network, needn't wait out a long backoff. */
    @Test
    fun retryNowEndsTheWaitBetweenDials() {
        val dials = AtomicInteger()
        val dialer = AgentDialer {
            dials.incrementAndGet()
            throw IOException("down")
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val channel = ControlChannel(scope, "test", minBackoffMs = 3_600_000L)
            channel.start(dialer)
            val deadline = System.currentTimeMillis() + 5_000
            while (dials.get() < 1 && System.currentTimeMillis() < deadline) Thread.sleep(5)
            while (dials.get() < 2 && System.currentTimeMillis() < deadline) {
                channel.retryNow()
                Thread.sleep(5)
            }
            // A retry too many may go out before the second dial is counted.
            assertTrue("${dials.get()} dials", dials.get() >= 2)
            channel.stop()
        } finally {
            scope.cancel()
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val agents = mutableListOf<FakeAgent>()

    @After
    fun tearDown() {
        scope.cancel()
        agents.forEach { it.close() }
    }

    private fun agent(serve: (FakeConn) -> Unit) = FakeAgent(serve = serve).also { agents += it }

    private fun ControlChannel.awaitUp() = runBlocking { withTimeout(5_000) { link.first { it is ControlChannel.Link.Up } } }

    @Test
    fun dialsTheStreamItIsFor() {
        val asked = LinkedBlockingQueue<String>()
        val a = agent { c ->
            asked.put(c.hello.getString("stream"))
            while (c.readJson() != null) Unit
        }
        for ((ch, kind) in listOf(ControlChannel(scope, "test") to "control", ControlChannel(scope, "test", stream = Wire.STREAM_WATCH) to "watch")) {
            ch.start(a.dialer)
            assertEquals(kind, asked.poll(5, TimeUnit.SECONDS))
            ch.stop()
        }
    }

    /** An older agent's refusal has no code, only the text. */
    @Test
    fun aRefusalKeepsItsCode() {
        for (codes in listOf(true, false)) {
            val a = FakeAgent(codes, refuse = { Refusal("unknown stream \"watch\"", Wire.CODE_UNKNOWN_STREAM) }) {}.also { agents += it }
            val ch = ControlChannel(scope, "test", minBackoffMs = 1, stream = Wire.STREAM_WATCH)
            ch.start(a.dialer)
            val refused = runBlocking { withTimeout(5_000) { ch.link.first { it is ControlChannel.Link.Refused } } } as ControlChannel.Link.Refused
            assertEquals("codes sent: $codes", "unknown-stream", refused.code)
        }
    }

    @Test
    fun aLateAnswerDoesNotSettleTheNextRequest() {
        val a = agent { c ->
            var unanswered: Int? = null
            while (true) {
                val req = c.readJson() ?: break
                if (req.optString("type") != "history") continue
                val first = unanswered
                if (first == null) {
                    unanswered = req.getInt("id")
                    continue
                }
                c.send(JSONObject().put("type", "history").put("id", first).put("entries", listOf("late")))
                c.send(JSONObject().put("type", "history").put("id", req.getInt("id")).put("entries", listOf("right")))
            }
        }
        val ch = ControlChannel(scope, "test")
        ch.start(a.dialer)
        ch.awaitUp()
        runBlocking {
            val timedOut = runCatching { ch.call(JSONObject().put("type", "history"), timeoutMs = 300) }
            assertTrue(timedOut.exceptionOrNull() is IOException)
            val answer = ch.call(JSONObject().put("type", "history"))
            assertEquals("right", answer.getJSONArray("entries").getString(0))
        }
    }

    @Test
    fun aSilentAgentIsDroppedAndRedialed() {
        // Reads pings and never answers, like a guest that hung.
        val a = agent { c -> while (c.readJson() != null) Unit }
        val ch = ControlChannel(scope, "test", keepaliveMs = 100)
        ch.start(a.dialer)
        ch.awaitUp()
        runBlocking {
            withTimeout(5_000) {
                ch.link.first { it == ControlChannel.Link.Down }
                while (a.connections.get() < 2) delay(20)
            }
        }
    }

    @Test
    fun anAgentAnsweringPingsStaysConnected() {
        val a = agent { c ->
            while (true) {
                val req = c.readJson() ?: break
                if (req.optString("type") == "ping") c.send(JSONObject().put("type", "pong"))
            }
        }
        val ch = ControlChannel(scope, "test", keepaliveMs = 100)
        ch.start(a.dialer)
        ch.awaitUp()
        Thread.sleep(1_000)
        assertTrue(ch.link.value is ControlChannel.Link.Up)
        assertEquals(1, a.connections.get())
    }

    /** The clock runs on through a deep sleep while the keepalive's delay stands still. */
    @Test
    fun aDeepSleepDoesNotDropAnAgentThatAnswers() {
        val slept = AtomicLong()
        val pings = AtomicInteger()
        val a = agent { c ->
            while (true) {
                val req = c.readJson() ?: break
                if (req.optString("type") != "ping") continue
                pings.incrementAndGet()
                c.send(JSONObject().put("type", "pong"))
            }
        }
        val ch = ControlChannel(scope, "test", keepaliveMs = 400, now = { System.currentTimeMillis() + slept.get() })
        ch.start(a.dialer)
        ch.awaitUp()
        repeat(3) {
            val before = pings.get()
            slept.addAndGet(600_000)
            runBlocking { withTimeout(20_000) { while (pings.get() < before + 2) delay(5) } }
        }
        assertTrue(ch.link.value is ControlChannel.Link.Up)
        assertEquals(1, a.connections.get())
    }

    /** A collector that misses the drop between them must still see a change. */
    @Test
    fun eachConnectionIsANewLink() {
        val streams = LinkedBlockingQueue<FakeConn>()
        val a = agent { c ->
            streams.put(c)
            while (c.readJson() != null) Unit
        }
        val ch = ControlChannel(scope, "test")
        ch.start(a.dialer)
        val first = ch.awaitUp()
        streams.take().input.close()
        runBlocking { withTimeout(5_000) { ch.link.first { it == ControlChannel.Link.Down } } }
        assertNotEquals(first, ch.awaitUp())
    }

    @Test
    fun anUnreadablePushKeepsTheLink() {
        val a = agent { c ->
            c.send("not json")
            // A profile without its name: GuestConfig.parse throws.
            c.send("""{"type":"config","terminal":{"profiles":[{}]}}""")
            c.send(JSONObject().put("type", "config").put("hostname", "phone"))
            while (c.readJson() != null) Unit
        }
        val ch = ControlChannel(scope, "test")
        ch.start(a.dialer)
        val cfg = runBlocking { withTimeout(5_000) { ch.config.first { it != null } } }
        assertEquals("phone", cfg!!.hostname)
        assertEquals(1, a.connections.get())
        assertTrue(ch.link.value is ControlChannel.Link.Up)
    }

    @Test
    fun aRebootForgetsTheLastBootsListeners() {
        val a = agent { c ->
            c.send(JSONObject().put("type", "config").put("hostname", "phone"))
            c.send("""{"type":"port-listeners","lan":false,"ports":[8080]}""")
            while (c.readJson() != null) Unit
        }
        val ch = ControlChannel(scope, "test")
        ch.follow(VmState.Running, a.dialer)
        runBlocking { withTimeout(5_000) { ch.portListeners.first { it != null } } }
        ch.follow(VmState.Starting, a.dialer)
        assertNull(ch.portListeners.value)
        assertNull(ch.config.value)
        assertEquals(ControlChannel.Link.Down, ch.link.value)
    }

    @Test
    fun stopEndsTheStreamAndFailsTheWaitingCall() {
        val a = agent { c -> while (c.readJson() != null) Unit }
        val ch = ControlChannel(scope, "test")
        ch.start(a.dialer)
        ch.awaitUp()
        runBlocking {
            val call = scope.async { runCatching { ch.call(JSONObject().put("type", "history"), timeoutMs = 10_000) } }
            delay(100)
            ch.stop()
            val result = withTimeout(2_000) { call.await() }
            assertTrue(result.exceptionOrNull() is IOException)
        }
        assertEquals(ControlChannel.Link.Down, ch.link.value)
    }

    /** An agent that says [first] at once and [late] only after [release], which a close doesn't cut off: it was read before that. */
    private class LateAgent(first: List<String>, late: List<String>) : AgentStream {
        /** Its reader waits for what's late. */
        val waiting = CountDownLatch(1)
        val release = CountDownLatch(1)
        private val rest = object : InputStream() {
            private val bytes = ByteArrayInputStream(late.lines())

            override fun read(): Int = held().read()

            override fun read(b: ByteArray, off: Int, len: Int): Int = held().read(b, off, len)

            private fun held(): InputStream {
                waiting.countDown()
                release.await()
                return bytes
            }
        }
        override val input: InputStream = SequenceInputStream(ByteArrayInputStream(first.lines()), rest)
        override val output = ByteArrayOutputStream()

        override fun shutdownOutput() = Unit
        override fun close() = Unit

        private companion object {
            fun List<String>.lines() = joinToString("") { it + "\n" }.toByteArray()
        }
    }

    /** Lets [agent] say the rest to a channel that has moved on, and waits until it's all heard. */
    private fun ControlChannel.leave(agent: LateAgent) {
        assertTrue(agent.waiting.await(5, TimeUnit.SECONDS))
        val left = scope.coroutineContext.job.children.toList()
        stop()
        clear()
        agent.release.countDown()
        runBlocking { withTimeout(5_000) { left.joinAll() } }
    }

    private val hello = """{"type":"hello","version":${Protocol.VERSION},"agent":"1"}"""

    /** The next guest's would be taken for it: its jobs, its questions. */
    @Test
    fun whatAStoppedStreamStillBringsIsDropped() {
        val agent = LateAgent(listOf(hello), listOf("""{"type":"config","hostname":"desk"}""", """{"type":"wake","inhibitors":[]}""", """{"type":"asks","asks":[]}"""))
        val ch = ControlChannel(scope, "test")
        val events = CopyOnWriteArrayList<String>()
        val heard = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        heard.launch { ch.events.collect { events += it.getString("type") } }
        ch.start({ agent })
        ch.leave(agent)
        heard.cancel()
        assertNull(ch.config.value)
        assertNull(ch.wake.value)
        assertEquals(emptyList<String>(), events)
    }

    @Test
    fun aRefusalAfterTheStopIsNoNews() {
        val agent = LateAgent(emptyList(), listOf("""{"type":"error","message":"no","code":"${Wire.CODE_UNKNOWN_STREAM}"}"""))
        val ch = ControlChannel(scope, "test")
        ch.start({ agent })
        ch.leave(agent)
        assertEquals(ControlChannel.Link.Down, ch.link.value)
    }
}
