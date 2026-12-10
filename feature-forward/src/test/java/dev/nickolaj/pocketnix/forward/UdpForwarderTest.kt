package dev.nickolaj.pocketnix.forward

import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.agent.AgentStream
import dev.nickolaj.pocketnix.agent.Datagrams
import dev.nickolaj.pocketnix.agent.FakeAgent
import dev.nickolaj.pocketnix.agent.FakeConn
import dev.nickolaj.pocketnix.agent.Forward
import dev.nickolaj.pocketnix.agent.Refusal
import dev.nickolaj.pocketnix.agent.Wire
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The forwarder against a fake agent that echoes each client's datagrams, or does as a test says. */
class UdpForwarderTest {
    private val loopback = InetAddress.getByName("127.0.0.1")
    private val open = CopyOnWriteArrayList<AutoCloseable>()

    @After
    fun closeAll() = open.reversed().forEach { runCatching { it.close() } }

    private fun <T : AutoCloseable> T.closing() = also { open += it }

    private fun client() = DatagramSocket(0, loopback).apply { soTimeout = TIMEOUT_MS.toInt() }.closing()

    private fun freePort() = DatagramSocket(0, loopback).use { it.localPort }

    private fun forward(lan: Boolean = false) = Forward("test", 9, freePort(), lan, udp = true)

    private fun echo(c: FakeConn) {
        val buf = ByteArray(Datagrams.MAX_PAYLOAD)
        while (true) {
            val n = Datagrams.read(c.input, buf)
            if (n < 0) return
            c.output.write(Datagrams.encode(buf, 0, n))
            c.output.flush()
        }
    }

    private fun DatagramSocket.say(port: Int, text: String) = send(DatagramPacket(text.toByteArray(), text.length, loopback, port))

    private fun DatagramSocket.hear(): String {
        val p = DatagramPacket(ByteArray(65535), 65535)
        receive(p)
        return String(p.data, 0, p.length)
    }

    private fun await(what: String, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + TIMEOUT_MS
        while (!condition()) {
            check(System.currentTimeMillis() < end) { "never: $what" }
            Thread.sleep(POLL_MS)
        }
    }

    @Test
    fun aClientsDatagramsCrossAndTheFirstIsntLost() {
        val agent = FakeAgent(serve = ::echo).closing()
        val fw = UdpForwarder(forward(), agent.dialer, "test").closing()
        val c = client()
        c.say(fw.localPort, "first")
        assertEquals("first", c.hear())
        c.say(fw.localPort, "second")
        assertEquals("second", c.hear())
        assertEquals("one stream per client address", 1, agent.connections.get())
    }

    @Test
    fun theHelloNamesTheGuestPort() {
        val hellos = CopyOnWriteArrayList<org.json.JSONObject>()
        val agent = FakeAgent {
            hellos += it.hello
            echo(it)
        }.closing()
        val fw = UdpForwarder(forward(), agent.dialer, "test").closing()
        val c = client()
        c.say(fw.localPort, "x")
        c.hear()
        assertEquals(Wire.STREAM_UDP, hellos.single().getString("stream"))
        assertEquals(9, hellos.single().getInt("port"))
    }

    @Test
    fun anEmptyDatagramCrossesBothWays() {
        val agent = FakeAgent(serve = ::echo).closing()
        val fw = UdpForwarder(forward(), agent.dialer, "test").closing()
        val c = client()
        c.say(fw.localPort, "")
        assertEquals("", c.hear())
    }

    @Test
    fun aBigDatagramGrowsTheBufferAndAfterItSmallOnesStillFit() {
        val agent = FakeAgent(serve = ::echo).closing()
        val fw = UdpForwarder(forward(), agent.dialer, "test").closing()
        val c = client()
        val big = "x".repeat(60_000)
        c.say(fw.localPort, "small")
        assertEquals("small", c.hear())
        c.say(fw.localPort, big)
        assertEquals(big, c.hear())
        c.say(fw.localPort, "small")
        assertEquals("small", c.hear())
    }

    @Test
    fun repliesLeaveFromTheForwardsSocket() {
        val agent = FakeAgent(serve = ::echo).closing()
        val fw = UdpForwarder(forward(), agent.dialer, "test").closing()
        val c = client()
        c.say(fw.localPort, "x")
        val p = DatagramPacket(ByteArray(16), 16)
        c.receive(p)
        assertEquals(fw.localPort, p.port)
    }

    @Test
    fun oneSlowDialHoldsUpNeitherOtherClientsNorTheSocket() {
        val gate = CountDownLatch(1)
        val dials = AtomicInteger()
        val agent = FakeAgent(serve = ::echo).closing()
        val dialer = AgentDialer {
            if (dials.getAndIncrement() == 0) gate.await()
            agent.dialer.dial()
        }
        val fw = UdpForwarder(forward(), dialer, "test").closing()
        val slow = client()
        slow.say(fw.localPort, "slow")
        await("the first dial begins") { dials.get() == 1 }
        val quick = client()
        quick.say(fw.localPort, "quick")
        assertEquals("quick", quick.hear())
        gate.countDown()
        assertEquals("what waited arrives once it's open", "slow", slow.hear())
    }

    @Test
    fun datagramsWaitBoundedWhileTheStreamOpensAndLaterOnesDrop() {
        val gate = CountDownLatch(1)
        val agent = FakeAgent(serve = ::echo).closing()
        val fw = UdpForwarder(
            forward(),
            AgentDialer {
                gate.await()
                agent.dialer.dial()
            },
            "test"
        ).closing()
        val c = client()
        val sent = UdpForwarder.MAX_QUEUED_DATAGRAMS + 10
        repeat(sent) { c.say(fw.localPort, "$it") }
        await("the overflow is counted") { fw.droppedQueued == 10L }
        gate.countDown()
        repeat(UdpForwarder.MAX_QUEUED_DATAGRAMS) { assertEquals("in order, from the first", "$it", c.hear()) }
    }

    @Test
    fun aSilentClientEndsItsStreamAndTheAgentSeesTheEnd() {
        val ended = CountDownLatch(1)
        val agent = FakeAgent {
            echo(it)
            ended.countDown()
        }.closing()
        val fw = UdpForwarder(forward(), agent.dialer, "test", idleMs = 100).closing()
        val c = client()
        c.say(fw.localPort, "x")
        c.hear()
        assertTrue(ended.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
        await("its slot frees") { fw.flowCount == 0 }
    }

    @Test
    fun trafficEitherWayKeepsAClientUp() {
        val agent = FakeAgent {
            // Keeps talking while the client stays quiet.
            while (true) {
                it.output.write(Datagrams.encode("tick".toByteArray()))
                it.output.flush()
                Thread.sleep(20)
            }
        }.closing()
        val fw = UdpForwarder(forward(), agent.dialer, "test", idleMs = 200).closing()
        val c = client()
        c.say(fw.localPort, "x")
        val until = System.currentTimeMillis() + 600
        while (System.currentTimeMillis() < until) c.hear()
        assertEquals(1, fw.flowCount)
    }

    @Test
    fun aSourcePastTheCapIsDroppedNotQueued() {
        val agent = FakeAgent(serve = ::echo).closing()
        val fw = UdpForwarder(forward(), agent.dialer, "test", maxFlows = 1).closing()
        val a = client()
        a.say(fw.localPort, "a")
        assertEquals("a", a.hear())
        val b = client()
        b.say(fw.localPort, "b")
        await("the drop is counted") { fw.droppedPastCap == 1L }
        assertEquals(1, agent.connections.get())
    }

    @Test
    fun aClientTheGuestNeverAnsweredLosesItsSlotToANewSourceAfterProbation() {
        // Answers nothing, as a forged source's service wouldn't get a reply through to anyone real.
        val agent = FakeAgent { conn -> while (Datagrams.read(conn.input, ByteArray(Datagrams.MAX_PAYLOAD)) >= 0) Unit }.closing()
        val fw = UdpForwarder(forward(), agent.dialer, "test", idleMs = 60_000, maxFlows = 1).closing()
        val forged = client()
        forged.say(fw.localPort, "x")
        await("its stream is up") { agent.connections.get() == 1 }
        val real = client()
        await("the new source gets a slot") {
            real.say(fw.localPort, "y")
            agent.connections.get() == 2
        }
    }

    @Test
    fun aFailingDialEndsTheClientAndTheNextDatagramTriesAgain() {
        val fail = AtomicInteger(1)
        val agent = FakeAgent(serve = ::echo).closing()
        val fw = UdpForwarder(
            forward(),
            AgentDialer {
                if (fail.getAndDecrement() > 0) throw IOException("no agent yet")
                agent.dialer.dial()
            },
            "test"
        ).closing()
        val c = client()
        c.say(fw.localPort, "lost")
        await("the client ended") { fw.flowCount == 0 && fail.get() <= 0 }
        c.say(fw.localPort, "kept")
        assertEquals("kept", c.hear())
    }

    @Test
    fun anAgentTooOldForItSaysSoOnceAndTheForwardStays() {
        val agent = FakeAgent(refuse = { Refusal("unknown stream \"udp\"", Wire.CODE_UNKNOWN_STREAM) }, serve = {}).closing()
        val fw = UdpForwarder(forward(), agent.dialer, "test").closing()
        val c = client()
        c.say(fw.localPort, "x")
        await("the refusal is known") { fw.problem != null }
        assertTrue(fw.problem!!, "too old" in fw.problem!!)
    }

    private class FakeStream(override val input: InputStream, override val output: OutputStream = ByteArrayOutputStream()) : AgentStream {
        @Volatile var closed = false

        override fun shutdownOutput() = Unit

        override fun close() {
            closed = true
            input.close()
        }
    }

    private val helloReply = """{"type":"hello","version":1}""" + "\n"

    private fun stream(bytes: ByteArray) = FakeStream(ByteArrayInputStream(helloReply.toByteArray() + bytes))

    @Test
    fun aStreamEndingInsideADatagramEndsTheClientNotTheForward() {
        val streams = CopyOnWriteArrayList<FakeStream>()
        val fw = UdpForwarder(forward(), AgentDialer { stream(byteArrayOf(0, 5, 1)).also { streams += it } }, "test").closing()
        val c = client()
        c.say(fw.localPort, "x")
        await("the stream closed") { streams.singleOrNull()?.closed == true }
        await("the client ended") { fw.flowCount == 0 }
        c.say(fw.localPort, "again")
        await("a new stream") { streams.size == 2 }
    }

    @Test
    fun aLengthOverTheMaximumEndsTheClient() {
        val fw = UdpForwarder(forward(), AgentDialer { stream(byteArrayOf(-1, -1)) }, "test").closing()
        val c = client()
        c.say(fw.localPort, "x")
        await("the client ended") { fw.flowCount == 0 }
    }

    @Test
    fun aReplyFollowingAStreamErrorComesFromTheNextStream() {
        val conns = AtomicInteger()
        val agent = FakeAgent {
            if (conns.getAndIncrement() > 0) echo(it)
        }.closing()
        val fw = UdpForwarder(forward(), agent.dialer, "test").closing()
        val c = client()
        c.say(fw.localPort, "x")
        await("the first stream ended") { conns.get() == 1 && fw.flowCount == 0 }
        c.say(fw.localPort, "y")
        assertEquals("y", c.hear())
    }

    @Test
    fun closingEndsEveryClientAndNothingStaysBlocked() {
        val ended = AtomicInteger()
        val agent = FakeAgent {
            echo(it)
            ended.incrementAndGet()
        }.closing()
        val fw = UdpForwarder(forward(), agent.dialer, "test")
        val a = client()
        val b = client()
        a.say(fw.localPort, "a")
        a.hear()
        b.say(fw.localPort, "b")
        b.hear()
        val threads = Thread.getAllStackTraces().keys.filter { it.name.startsWith("udp-${fw.localPort}") }
        assertTrue(threads.toString(), threads.isNotEmpty())
        fw.close()
        fw.close()
        await("the agent saw both end") { ended.get() == 2 }
        await("no thread is left") { threads.none { it.isAlive } }
    }

    @Test
    fun aDialThatFinishesAfterTheCloseIsClosedAtOnce() {
        val gate = CountDownLatch(1)
        val started = CountDownLatch(1)
        val stream = FakeStream(ByteArrayInputStream(helloReply.toByteArray()))
        val fw = UdpForwarder(
            forward(),
            AgentDialer {
                started.countDown()
                gate.await()
                stream
            },
            "test"
        )
        val c = client()
        c.say(fw.localPort, "x")
        assertTrue(started.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
        fw.close()
        gate.countDown()
        await("the late stream closed") { stream.closed }
    }

    @Test
    fun aHungDialFreesItsSlotAtTheIdleLimit() {
        val gate = CountDownLatch(1)
        val fw = UdpForwarder(
            forward(),
            AgentDialer {
                gate.await()
                throw IOException("gave up")
            },
            "test",
            idleMs = 100
        ).closing()
        val c = client()
        c.say(fw.localPort, "x")
        await("the slot frees") { fw.flowCount == 0 }
        gate.countDown()
    }

    @Test
    fun aHeldPortIsRaisedAtOnceAndSoReuseStaysOff() {
        // A holder willing to share is what proves the forwarder isn't: both would have to ask for it.
        val held = DatagramSocket(null as SocketAddress?).apply {
            reuseAddress = true
            bind(InetSocketAddress(loopback, 0))
        }.closing()
        val raised = runCatching { UdpForwarder(Forward("clash", 9, held.localPort, false, udp = true), AgentDialer { throw IOException("unused") }, "test") }
        assertNotNull(raised.exceptionOrNull() as? SocketException)
    }

    @Test
    fun itBindsLoopbackUnlessLan() {
        val fw = UdpForwarder(forward(lan = false), AgentDialer { throw IOException("unused") }, "test").closing()
        // Holding it on another loopback address is no clash for 127.0.0.1's bind, which a wildcard's would be.
        DatagramSocket(fw.localPort, InetAddress.getByName("127.0.0.2")).close()
    }

    @Test
    fun theFramingIsTheGoEncoding() {
        assertArrayEquals(byteArrayOf(0, 2, 'h'.code.toByte(), 'i'.code.toByte()), Datagrams.encode("xhiy".toByteArray(), 1, 2))
    }

    @Test
    fun thePortIsFreeAsSoonAsCloseReturns() {
        val agent = FakeAgent(serve = ::echo).closing()
        repeat(CLOSE_ROUNDS) { round ->
            val port = freePort()
            // The reader is blocked in receive: the JDK defers the socket's close until it leaves.
            UdpForwarder(Forward("test", 9, port, false, udp = true), agent.dialer, "test").close()
            val rebound = runCatching { DatagramSocket(InetSocketAddress(loopback, port)).close() }
            assertTrue("round $round: ${rebound.exceptionOrNull()}", rebound.isSuccess)
        }
    }

    private companion object {
        const val TIMEOUT_MS = 10_000L
        const val CLOSE_ROUNDS = 200
        const val POLL_MS = 5L
    }
}
