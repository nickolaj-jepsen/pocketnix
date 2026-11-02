package dev.nickolaj.pocketnix.gui

import dev.nickolaj.pocketnix.agent.AgentException
import dev.nickolaj.pocketnix.agent.FakeAgent
import dev.nickolaj.pocketnix.agent.Refusal
import dev.nickolaj.pocketnix.agent.TcpDialer
import dev.nickolaj.pocketnix.agent.Wire
import java.net.ServerSocket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A compositor that is down shows as a GUI not running: no crash, no [GuiLink.connected], and the link waits for it. */
class GuiLinkUnavailableTest {
    private val events = LinkedBlockingQueue<String>()

    private val listener = object : GuiLink.Listener {
        override fun connected(hello: GuiMessage.Hello) {
            events.add("connected")
        }

        override fun message(msg: GuiMessage) = Unit

        override fun disconnected(error: Throwable?) {
            events.add("disconnected")
        }

        override fun disabled(reason: AgentException) {
            events.add("disabled")
        }
    }

    private fun waitFor(what: String, done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!done()) {
            assertTrue("timed out waiting for $what", System.currentTimeMillis() < deadline)
            Thread.sleep(10)
        }
    }

    @Test
    fun aBackendDownIsNotRunningAndComesUpLater() {
        val down = AtomicBoolean(true)
        val agent = FakeAgent(refuse = { if (down.get()) Refusal("GUI socket: no such file", Wire.CODE_UNAVAILABLE) else null }) { conn ->
            conn.output.write(CompositorFrames().hello("i-1").ready().bytes())
            conn.output.flush()
            // Until the link closes: returning here would end the stream under an assertion on it.
            while (conn.input.read() >= 0) Unit
        }
        agent.use {
            val link = GuiLink("pocketnix test", listener)
            link.start(agent.dialer)
            try {
                // It keeps trying, which is what brings the GUI back.
                waitFor("two refused dials") { agent.connections.get() >= 2 }
                assertFalse(link.connected)
                assertEquals(emptyList<String>(), events.toList())

                down.set(false)
                assertEquals("connected", events.poll(10, TimeUnit.SECONDS))
                assertTrue(link.connected)
            } finally {
                link.stop()
            }
        }
    }

    /** What the app sees of a compositor that drops the stream it's handed: the stream ending before any Hello. */
    @Test
    fun aStreamEndedBeforeItsHelloIsNotRunning() {
        val server = ServerSocket(0)
        val accepted = LinkedBlockingQueue<Unit>()
        Thread {
            while (true) {
                val s = runCatching { server.accept() }.getOrNull() ?: break
                s.close()
                accepted.add(Unit)
            }
        }.apply { isDaemon = true }.start()
        server.use {
            val link = GuiLink("pocketnix test", listener)
            link.start(TcpDialer("127.0.0.1", server.localPort))
            try {
                repeat(2) { assertNotNull("the link stopped dialing", accepted.poll(10, TimeUnit.SECONDS)) }
                assertFalse(link.connected)
                assertEquals(emptyList<String>(), events.toList())
            } finally {
                link.stop()
            }
        }
    }

    /** The compositor answers the Hello: one that never does must not hold the link past [GuiLink.stop]. */
    @Test
    fun stopWakesALinkWaitingForTheHello() {
        val server = ServerSocket(0)
        server.use {
            val link = GuiLink("pocketnix test", listener)
            link.start(TcpDialer("127.0.0.1", server.localPort))
            val s = server.accept()
            s.use {
                s.soTimeout = 10_000
                // The app's Hello line: the link is now waiting for the answer.
                val input = s.getInputStream()
                while (input.read() != '\n'.code) Unit
                assertFalse(link.connected)
                link.stop()
                assertEquals(-1, input.read())
            }
            assertEquals(emptyList<String>(), events.toList())
        }
    }
}
