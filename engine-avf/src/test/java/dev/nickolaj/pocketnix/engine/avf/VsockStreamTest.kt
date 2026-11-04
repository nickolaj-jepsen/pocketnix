package dev.nickolaj.pocketnix.engine.avf

import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class VsockStreamTest {
    private class FakeDescriptor : StreamDescriptor {
        val incoming = LinkedBlockingQueue<ByteArray>()
        val written = ByteArrayOutputStream()
        var shutdowns = 0
        var closes = 0
        var shutdownDenied = false
        private val woken = CountDownLatch(1)

        override fun awaitReadable(): Boolean {
            while (true) {
                if (incoming.isNotEmpty()) return true
                if (woken.await(1, TimeUnit.MILLISECONDS)) return false
            }
        }

        override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
            val next = incoming.take()
            System.arraycopy(next, 0, buffer, offset, next.size)
            return next.size
        }

        override fun write(buffer: ByteArray, offset: Int, count: Int): Int {
            // Short writes are the platform's right.
            val n = minOf(count, 3)
            written.write(buffer, offset, n)
            return n
        }

        override fun shutdownOutput() {
            if (shutdownDenied) throw SecurityException("avc: denied { shutdown }")
            shutdowns++
        }

        var outputShut = false

        override fun wakeReader() = woken.countDown()

        override fun shutdown() {
            outputShut = true
        }

        override fun close() {
            closes++
        }
    }

    private val fd = FakeDescriptor()
    private val stream = VsockStream(fd)

    @Test
    fun bytesCrossBothWaysThroughShortWrites() {
        fd.incoming.add("hello".toByteArray())
        val buf = ByteArray(16)
        assertEquals(5, stream.input.read(buf))
        assertEquals("hello", String(buf, 0, 5))
        stream.output.write("a long write".toByteArray())
        assertArrayEquals("a long write".toByteArray(), fd.written.toByteArray())
    }

    @Test
    fun theFarEndGoingIsTheEnd() {
        fd.incoming.add(ByteArray(0))
        assertEquals(-1, stream.input.read(ByteArray(4)))
    }

    @Test
    fun availableAnswersRatherThanThrows() {
        assertEquals(0, stream.input.available())
    }

    @Test
    fun closeWakesABlockedRead() {
        val result = LinkedBlockingQueue<Int>()
        val reader = Thread { result.add(stream.input.read(ByteArray(4))) }
        reader.start()
        // Whichever comes first, the read returns.
        Thread.sleep(20)
        stream.close()
        assertEquals(-1, result.poll(5, TimeUnit.SECONDS))
    }

    @Test
    fun closingOneWayLeavesTheOtherAndReleasesOnceBothAreClosed() {
        stream.input.close()
        assertEquals("input closed", -1, stream.input.read(ByteArray(4)))
        stream.output.write("still".toByteArray())
        assertEquals(0, fd.closes)
        stream.output.close()
        assertEquals(1, fd.closes)
        assertThrows(java.io.IOException::class.java) { stream.output.write(1) }
    }

    @Test
    fun closingTheInputLeavesTheSocketsWayOutAlone() {
        stream.input.close()
        assertTrue("not shut down under the output's feet", !fd.outputShut)
        stream.output.close()
        assertTrue(fd.outputShut)
    }

    @Test
    fun closeCanBeCalledRepeatedlyAndReleasesOnce() {
        stream.close()
        stream.close()
        stream.input.close()
        stream.output.close()
        assertEquals(1, fd.closes)
    }

    @Test
    fun aCloseWaitsForACallInProgressBeforeReleasing() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val slow = object : StreamDescriptor by fd {
            override fun write(buffer: ByteArray, offset: Int, count: Int): Int {
                entered.countDown()
                release.await()
                return count
            }
        }
        val s = VsockStream(slow)
        val writer = Thread { s.output.write(byteArrayOf(1)) }
        writer.start()
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        s.close()
        assertEquals("not under the write's feet", 0, fd.closes)
        release.countDown()
        writer.join(5_000)
        assertEquals(1, fd.closes)
    }

    @Test
    fun aDeniedShutdownIsNoCrash() {
        fd.shutdownDenied = true
        stream.shutdownOutput()
        stream.output.write(1)
    }

    @Test
    fun halfCloseAsksForIt() {
        stream.shutdownOutput()
        assertEquals(1, fd.shutdowns)
    }
}
