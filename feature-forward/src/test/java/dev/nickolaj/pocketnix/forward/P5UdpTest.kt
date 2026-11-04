package dev.nickolaj.pocketnix.forward

import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.agent.AgentStream
import dev.nickolaj.pocketnix.agent.Forward
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class P5UdpTest {
    private val loopback = InetAddress.getByName("127.0.0.1")
    private fun freePort() = DatagramSocket(0, loopback).use { it.localPort }

    /** A flow evicted while every dial is hung must still end: nothing else ever closes its stream afterwards. */
    @Test fun anEvictedClientStillEndsWhenDialsAreHung() {
        val gate = CountDownLatch(1)
        val streams = CopyOnWriteArrayList<S>()
        val fw = UdpForwarder(
            Forward("t", 9, freePort(), false, udp = true),
            AgentDialer {
                gate.await()
                S().also { streams += it }.let { s -> s }
            },
            "t",
            idleMs = 60_000,
            maxFlows = 2
        )
        val socks = List(3) { DatagramSocket(0, loopback) }
        fun say(i: Int) = socks[i].send(DatagramPacket(byteArrayOf(1), 1, loopback, fw.localPort))
        say(0)
        say(1)
        val end0 = System.currentTimeMillis() + 3000
        while (fw.flowCount < 2 && System.currentTimeMillis() < end0) Thread.sleep(10)
        Thread.sleep(UdpForwarder.PROBATION_MS + 200)
        say(2) // at the cap, both on probation, both dials hung
        Thread.sleep(200)
        val countAfter = fw.flowCount
        gate.countDown()
        Thread.sleep(500)
        fw.close()
        Thread.sleep(300)
        val open = streams.count { !it.closed }
        socks.forEach { it.close() }
        assertEquals("flows=$countAfter, streams left open after close of ${streams.size}", 0, open)
    }

    class S : AgentStream {
        @Volatile var closed = false
        private val w = PipedOutputStream()
        private val r = PipedInputStream(w, 65536)

        // A Hello's reply the client takes as OK, then nothing: the read blocks.
        override val input: InputStream = java.io.SequenceInputStream(
            ByteArrayInputStream(HELLO),
            object : InputStream() {
                override fun read(): Int {
                    synchronized(this@S) { while (!closed) (this@S as Object).wait(50) }
                    return -1
                }
            }
        )
        override val output = ByteArrayOutputStream()
        override fun shutdownOutput() = Unit
        override fun close() {
            closed = true
        }
    }
    companion object {
        val HELLO: ByteArray = ("{\"type\":\"hello\",\"version\":1}" + "\n").toByteArray()
    }
}
