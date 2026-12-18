package dev.nickolaj.pocketnix.engine.avf

import android.os.ParcelFileDescriptor
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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

        val socket = ParcelFileDescriptor(null as ParcelFileDescriptor?)

        override fun give() = socket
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
        assertThrows(IOException::class.java) { stream.output.write(1) }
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
    fun aHandedOverDescriptorStaysOpen() {
        assertSame(fd.socket, stream.handOver())
        stream.close()
        stream.input.close()
        stream.output.close()
        stream.shutdownOutput()
        assertEquals(0, fd.closes)
        assertEquals(0, fd.shutdowns)
        assertFalse("not shut down under its new owner's feet", fd.outputShut)
        assertNull("there's only one to give", stream.handOver())
    }

    @Test
    fun aHandedOverStreamReadsNothing() {
        fd.incoming.add("hello".toByteArray())
        stream.handOver()
        assertEquals(-1, stream.input.read(ByteArray(8)))
        assertThrows(IOException::class.java) { stream.output.write(1) }
        assertEquals("what's there is the new owner's to read", 1, fd.incoming.size)
    }

    @Test
    fun aClosedStreamHasNothingToHandOver() {
        stream.close()
        assertNull(stream.handOver())
    }

    @Test
    fun halfCloseAsksForIt() {
        stream.shutdownOutput()
        assertEquals(1, fd.shutdowns)
    }
}
