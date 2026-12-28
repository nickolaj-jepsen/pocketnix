package dev.nickolaj.pocketnix.terminal

import dev.nickolaj.pocketnix.agent.FakeAgent
import dev.nickolaj.pocketnix.agent.Frames
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a tab tells when the app ends its stream: a hang-up is no news, a guest's stop is a lost link. */
class PtyBackendDisconnectTest {
    private val opened = CountDownLatch(1)
    private val agent = FakeAgent { c ->
        opened.countDown()
        while (Frames.read(c.input) != null) {
            // A session lasts until its stream ends.
        }
    }

    @After
    fun tearDown() = agent.close()

    private class Exit : TerminalBackend.Sink {
        val done = CountDownLatch(1)

        @Volatile var reason: String? = null

        override fun onOutput(data: ByteArray, offset: Int, count: Int) = true

        override fun onExit(status: Int?, reason: String?) {
            this.reason = reason
            done.countDown()
        }
    }

    private fun started(): Pair<PtyBackend, Exit> {
        val backend = PtyBackend(agent.dialer, "shell", "test", hostName = { "desk" })
        val exit = Exit()
        backend.start(80, 24, 1, 1, exit)
        assertTrue(opened.await(5, TimeUnit.SECONDS))
        return backend to exit
    }

    @Test
    fun aDisconnectIsALostLinkAsTheGuestsStopWas() {
        val (backend, exit) = started()
        backend.disconnect()
        assertTrue(exit.done.await(5, TimeUnit.SECONDS))
        assertEquals(PtyEnd.Lost(kept = false).text("desk"), exit.reason)
    }

    @Test
    fun aCloseIsAHangUp() {
        val (backend, exit) = started()
        backend.close()
        assertTrue(exit.done.await(5, TimeUnit.SECONDS))
        assertNull(exit.reason)
    }

    /** A dial still under way when the guest goes must not leave a session on it. */
    @Test
    fun aDisconnectBeforeTheDialEndsReportsTheLostLinkToo() {
        val backend = PtyBackend(agent.dialer, "shell", "test", hostName = { "desk" })
        backend.disconnect()
        val exit = Exit()
        backend.start(80, 24, 1, 1, exit)
        assertTrue(exit.done.await(5, TimeUnit.SECONDS))
        assertEquals(PtyEnd.Lost(kept = false).text("desk"), exit.reason)
    }
}
