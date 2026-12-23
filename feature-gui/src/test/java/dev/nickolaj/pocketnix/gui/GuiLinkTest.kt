package dev.nickolaj.pocketnix.gui

import dev.nickolaj.pocketnix.agent.FakeAgent
import dev.nickolaj.pocketnix.agent.Frames
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GuiLinkTest {
    private val events = LinkedBlockingQueue<Any>()

    private val listener = object : GuiLink.Listener {
        override fun connected(hello: GuiMessage.Hello) {
            events.add(hello)
        }

        override fun message(msg: GuiMessage) {
            events.add(msg)
        }

        override fun disconnected(error: Throwable?) {
            events.add("disconnected")
        }
    }

    private fun next(): Any = events.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("nothing from the link")

    @Test
    fun saysHelloAndReconnectsAfterADrop() {
        val hellos = LinkedBlockingQueue<JSONObject>()
        val acks = LinkedBlockingQueue<ByteArray>()
        val agent = FakeAgent { conn ->
            hellos.add(conn.hello)
            val h = Frames.read(conn.input)!!
            assertEquals(GuiWire.JSON, h.type)
            val appHello = JSONObject(String(h.payload))
            hellos.add(appHello)
            conn.output.write(CompositorFrames().hello("i-1").toplevel(4, "foot").ready().bytes())
            conn.output.flush()
            // The link's first message after the replay, then a drop.
            Frames.read(conn.input)?.let { acks.add(Frames.encode(it.type, it.payload)) }
        }
        agent.use {
            val link = GuiLink("pocketnix test", listener)
            link.start(agent.dialer, hashes = true)
            try {
                for (round in 1..2) {
                    assertEquals("gui", hellos.poll(5, TimeUnit.SECONDS)!!.getString("stream"))
                    val app = hellos.poll(5, TimeUnit.SECONDS)!!
                    assertEquals("hello", app.getString("type"))
                    assertEquals(GuiWire.VERSION, app.getInt("version"))
                    assertEquals(GuiWire.MIN_VERSION, app.getInt("minVersion"))
                    assertTrue(app.getBoolean("hashes"))

                    assertEquals(GuiMessage.Hello(2, "test", "i-1"), next())
                    assertEquals(4, (next() as GuiMessage.Toplevel).id)
                    assertEquals(GuiMessage.Ready, next())
                    link.send(Gui.presented(4, round))
                    assertArrayEquals(Gui.presented(4, round), acks.poll(5, TimeUnit.SECONDS))
                    assertEquals("disconnected", next())
                }
            } finally {
                link.stop()
            }
        }
    }

    @Test
    fun aStoppedLinksLateEndLeavesTheNextOneConnected() {
        val heard = LinkedBlockingQueue<Int>()
        val go = CountDownLatch(1)
        val first = AtomicBoolean(true)
        val busyOnce = object : GuiLink.Listener by listener {
            override fun message(msg: GuiMessage) {
                val busy = first.getAndSet(false)
                events.add(msg)
                // The next start interrupts it.
                while (busy && runCatching { go.await() }.isFailure) Thread.yield()
            }
        }
        val agent = FakeAgent { conn ->
            Frames.read(conn.input)
            conn.output.write(CompositorFrames().hello().ready().bytes())
            conn.output.flush()
            while (true) heard.add((Frames.read(conn.input) ?: break).type)
        }
        agent.use {
            val link = GuiLink("pocketnix test", busyOnce)
            try {
                repeat(2) {
                    link.start(agent.dialer)
                    assertTrue(next() is GuiMessage.Hello)
                    assertEquals(GuiMessage.Ready, next())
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

    /** A guest whose compositor sends one PAGES commit straight after its hello. */
    private fun sendingPages(): FakeAgent = FakeAgent { conn ->
        Frames.read(conn.input)
        val commit = CompositorFrames().hello().commit(
            4, 4, 1, 1, listOf(intArrayOf(0, 0, 1, 1)), ByteArray(4), GuiWire.FLAG_BUFFER or GuiWire.FLAG_FULL,
            encoded = pageList(0x8000_0000L), encoding = GuiWire.ENCODING_PAGES
        )
        conn.output.write(commit.bytes())
        conn.output.flush()
        // Until the app hangs up.
        while (Frames.read(conn.input) != null) Unit
    }

    @Test
    fun aPagesCommitOnALinkNotOfferedGuestRamEndsTheConnectionUnread() {
        sendingPages().use { agent ->
            val link = GuiLink("pocketnix test", listener)
            link.start(agent.dialer, guestRam = false)
            try {
                assertTrue(next() is GuiMessage.Hello)
                assertEquals("disconnected", next())
            } finally {
                link.stop()
            }
        }
    }

    @Test
    fun aPagesCommitOnALinkOfferedGuestRamReachesTheListener() {
        sendingPages().use { agent ->
            val link = GuiLink("pocketnix test", listener)
            link.start(agent.dialer, guestRam = true)
            try {
                assertTrue(next() is GuiMessage.Hello)
                assertEquals(GuiWire.ENCODING_PAGES, (next() as GuiMessage.Group).commits.single().encoding)
            } finally {
                link.stop()
            }
        }
    }

    @Test
    fun aRefusalIsRetried() {
        var refused = 0
        val agent = FakeAgent { conn ->
            Frames.read(conn.input)
            if (refused++ == 0) {
                conn.output.write(Gui.json(JSONObject().put("type", "error").put("message", "busy")))
            } else {
                conn.output.write(CompositorFrames().hello().ready().bytes())
            }
            conn.output.flush()
            Thread.sleep(200)
        }
        agent.use {
            val link = GuiLink("pocketnix test", listener)
            link.start(agent.dialer)
            try {
                assertTrue(next() is GuiMessage.Hello)
                assertEquals(GuiMessage.Ready, next())
                assertTrue(agent.connections.get() >= 2)
            } finally {
                link.stop()
            }
        }
    }
}
