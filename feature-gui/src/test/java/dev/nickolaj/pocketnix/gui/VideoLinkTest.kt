package dev.nickolaj.pocketnix.gui

import dev.nickolaj.pocketnix.agent.AgentException
import dev.nickolaj.pocketnix.agent.FakeAgent
import dev.nickolaj.pocketnix.agent.Frames
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoLinkTest {
    private val events = LinkedBlockingQueue<String>()
    private val go = CountDownLatch(1)

    /** Its first connection stays in its message until [go]. */
    private val listener = object : VideoLink.Listener {
        private val first = AtomicBoolean(true)

        override fun connected(answer: VideoAnswer) {
            events.add("connected")
        }

        override fun message(msg: VideoMessage) {
            val busy = first.getAndSet(false)
            events.add("message")
            // The next start interrupts it.
            while (busy && runCatching { go.await() }.isFailure) Thread.yield()
        }

        override fun disconnected(error: Throwable?) {
            events.add("disconnected")
        }

        override fun refused(reason: AgentException) {}
        override fun closed() {}
    }

    private fun next(): String = events.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("nothing from the link")

    @Test
    fun aStoppedLinksLateEndLeavesTheNextOneConnected() {
        val heard = LinkedBlockingQueue<Int>()
        val answer = mapOf("width" to 16, "height" to 16, "scale" to 1.0, "codec" to "h264", "instance" to "i-1")
        val agent = FakeAgent(answer = { answer }) { conn ->
            Frames.write(conn.output, GuiWire.JSON, """{"type":"output","width":16,"height":16,"scale":1.0}""".toByteArray())
            conn.output.flush()
            while (true) heard.add((Frames.read(conn.input) ?: break).type)
        }
        agent.use {
            val link = VideoLink(listener)
            try {
                repeat(2) {
                    link.start(agent.dialer) { Video.hello("test", 16, 16, 1f) }
                    assertEquals("connected", next())
                    assertEquals("message", next())
                }
                go.countDown()
                assertEquals("disconnected", next())
                assertTrue(link.connected)
                link.send(Gui.close(4))
                assertEquals(GuiWire.JSON, heard.poll(5, TimeUnit.SECONDS))
            } finally {
                go.countDown()
                link.stop()
            }
        }
    }
}
