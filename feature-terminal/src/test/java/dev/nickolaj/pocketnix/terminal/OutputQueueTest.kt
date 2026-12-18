package dev.nickolaj.pocketnix.terminal

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OutputQueueTest {
    private val queue = OutputQueue(10)
    private val into = ByteArray(100)

    private fun write(text: String, replay: Boolean = false) = text.toByteArray().let { queue.write(it, 0, it.size, replay) {} }

    private fun read(max: Int = into.size) = String(into, 0, queue.read(into, max))

    @Test
    fun bytesComeOutInOrderAcrossTheBuffersEnd() {
        assertTrue(write("abcdefgh"))
        assertEquals("abcdef", read(6))
        assertTrue(write("ijklmnop"))
        assertEquals("ghijklmnop", read())
        assertEquals("", read())
        assertTrue(queue.isEmpty)
    }

    @Test
    fun aWriteLargerThanTheQueueGoesThroughAsItsRead() {
        val done = CountDownLatch(1)
        Thread {
            if (write("0123456789abcdefghijklmnopqrstuvwxyz")) done.countDown()
        }.start()
        val got = StringBuilder()
        val deadline = System.currentTimeMillis() + 5_000
        while (got.length < 36 && System.currentTimeMillis() < deadline) got.append(read(7))
        assertEquals("0123456789abcdefghijklmnopqrstuvwxyz", got.toString())
        assertTrue(done.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun aReadReturnsOnlyReplayOrOnlyLive() {
        write("old", replay = true)
        write("new")
        assertEquals("old", read())
        assertTrue(queue.replayed)
        assertEquals("new", read())
        assertFalse(queue.replayed)
    }

    @Test
    fun aClosedQueueRefusesWritesAndStillGivesWhatItHolds() {
        write("kept")
        queue.close()
        assertFalse(write("more"))
        assertEquals("kept", read())
    }
}
