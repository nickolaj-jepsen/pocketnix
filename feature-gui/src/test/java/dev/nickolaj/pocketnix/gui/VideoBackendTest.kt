package dev.nickolaj.pocketnix.gui

import android.content.ContextWrapper
import android.content.res.Resources
import android.util.DisplayMetrics
import android.view.SurfaceControl
import dev.nickolaj.pocketnix.agent.AgentStream
import dev.nickolaj.pocketnix.agent.FakeAgent
import dev.nickolaj.pocketnix.agent.FakeConn
import dev.nickolaj.pocketnix.agent.Frames
import dev.nickolaj.pocketnix.agent.Protocol
import dev.nickolaj.pocketnix.agent.Refusal
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.GuestRecord
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The desktop's lifetime and handshake (docs/video-protocol.md), against a stand-in for the bridge. */
class VideoBackendTest {
    private class Stream(val hello: JSONObject, val conn: FakeConn) {
        val received = LinkedBlockingQueue<Frames.Frame>()

        fun json(o: String) {
            synchronized(conn.output) { Frames.write(conn.output, GuiWire.JSON, o.toByteArray()) }
        }

        /** The next frame of [type], skipping others. */
        fun next(type: Int): Frames.Frame {
            while (true) {
                val f = received.poll(5, TimeUnit.SECONDS) ?: error("no frame of type $type")
                if (f.type == type) return f
            }
        }

        fun nextJson(type: String): JSONObject {
            while (true) {
                val o = JSONObject(String(next(GuiWire.JSON).payload))
                if (o.optString("type") == type) return o
            }
        }
    }

    private val streams = LinkedBlockingQueue<Stream>()
    private val refusals = LinkedBlockingQueue<Refusal>()
    private val agents = ArrayList<FakeAgent>()
    private val outputs = CopyOnWriteArrayList<String>()

    private val answer: (JSONObject) -> Map<String, Any> = { h ->
        mapOf("width" to h.getInt("width"), "height" to h.getInt("height"), "scale" to h.getDouble("scale"), "codec" to "h264", "instance" to "i-1")
    }

    private fun agent(): FakeAgent = FakeAgent(refuse = { refusals.poll() }, answer = answer) { conn ->
        val s = Stream(conn.hello, conn)
        streams.add(s)
        try {
            while (true) s.received.add(Frames.read(conn.input) ?: break)
        } catch (_: IOException) {
        }
    }.also { agents += it }

    @Volatile private var seen = true
    private val output = object : VideoOutput {
        override fun streamStarted(width: Int, height: Int) {
            outputs += "started ${width}x$height"
        }

        override fun unit(unit: VideoMessage.AccessUnit) {
            outputs += "unit ${unit.seq}"
        }

        override fun sizeChanged(width: Int, height: Int) {
            outputs += "size ${width}x$height"
        }

        override fun streamEnded() {
            outputs += "ended"
        }

        override fun attach(parent: SurfaceControl, width: Int, height: Int, drawn: () -> Unit) {}
        override fun visible(on: Boolean) {
            seen = on
        }
        override fun detach() {}
        override fun describe() = "fake"
    }

    private class PhoneContext : ContextWrapper(null) {
        @Suppress("DEPRECATION")
        override fun getResources(): Resources = object : Resources(null, null, null) {
            override fun getDisplayMetrics() = DisplayMetrics().apply {
                widthPixels = 1000
                heightPixels = 2000
                density = 2f
            }
        }
    }

    private object NoOverrides : OverrideStore {
        override fun load() = emptyMap<String, AppOverride>()
        override fun save(app: String, o: AppOverride?) {}
    }

    private var guest: GuestRecord = GuestRecord.Local("test", "avf")
    private lateinit var cantDecode: (String?) -> Unit
    private val backend = VideoBackend(PhoneContext(), "test", { guest }, NoOverrides) { _, failed ->
        cantDecode = failed
        output
    }

    private val toldFullscreen = CopyOnWriteArrayList<Boolean>()
    private val host = object : WindowHost {
        override val windowId = Video.WINDOW
        override val surface: WindowSurface? = null
        override fun dismiss() {}
        override fun toplevelChanged() {}
        override fun settingsChanged() {}
        override fun cursor(name: String) {}
        override fun minimize() {}
        override fun fullscreen(on: Boolean) {
            toldFullscreen += on
        }
    }

    @After
    fun tearDown() {
        backend.stop(closeWindows = true)
        agents.forEach { it.close() }
    }

    private fun waitFor(what: String, done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!done()) {
            assertTrue("timed out waiting for $what", System.currentTimeMillis() < deadline)
            Thread.sleep(10)
        }
    }

    private fun viewIs(width: Int, height: Int, scale: Float = 2f) {
        backend.bindForTest(host)
        backend.windowState(host, WindowState(Video.WINDOW, width, height, scale, focused = true, visible = true, maximized = true))
    }

    private fun stream(): Stream = streams.poll(10, TimeUnit.SECONDS) ?: error("no stream was opened")

    private fun assertNoStream(a: FakeAgent, connections: Int) {
        Thread.sleep(600)
        assertEquals("a redial", connections, a.connections.get())
    }

    private fun up(): Pair<FakeAgent, Stream> {
        val a = agent()
        backend.start(a.dialer, false)
        backend.open()
        viewIs(1000, 2000)
        val s = stream()
        waitFor("the answer") { backend.ready.value }
        return a to s
    }

    @Test
    fun theDesktopKeepsTheGuestItWasOpenedIn() {
        guest = GuestRecord.Remote("desk", "Desk", GuestRecord.Transport.TCP, "h", 1, "", "", null)
        backend.open()
        guest = GuestRecord.Local("test", "avf")
        assertEquals(listOf("desk"), backend.stripWindows.value.map { it.host })
    }

    @Test
    fun aDesktopStaysFullScreenUntilItEnds() {
        backend.open()
        backend.bindForTest(host)
        backend.setFullscreen(Video.WINDOW, true)
        assertEquals(listOf(true), toldFullscreen)
        assertTrue(backend.fullscreen(Video.WINDOW))
        backend.stop(closeWindows = true)
        assertFalse(backend.fullscreen(Video.WINDOW))
    }

    @Test
    fun theDesktopStartsWhenOpenedNotWithTheGuest() {
        val a = agent()
        backend.start(a.dialer, false)
        viewIs(1000, 2000)
        Thread.sleep(300)
        assertEquals(0, a.connections.get())
        assertEquals(emptyList<GuiWindow>(), backend.stripWindows.value)

        backend.open()
        assertEquals(listOf(Video.WINDOW), backend.stripWindows.value.map { it.id })
        val s = stream()
        assertEquals(Wire.STREAM_VIDEO, s.hello.getString("stream"))
        assertEquals(500, s.hello.getInt("width"))
        assertEquals(1000, s.hello.getInt("height"))
        assertEquals(1.0, s.hello.getDouble("scale"), 0.001)
        assertEquals("h264", s.hello.getJSONArray("codecs").getString(0))
    }

    @Test
    fun openingWaitsForAViewsSize() {
        val a = agent()
        backend.start(a.dialer, false)
        backend.open()
        Thread.sleep(300)
        assertEquals(0, a.connections.get())
        viewIs(1000, 2000)
        assertNotNull(stream())
    }

    @Test
    fun theKeyboardLayoutGoesRightAfterTheAnswer() {
        val (_, s) = up()
        assertNotNull(s.nextJson("keyboard-layout"))
    }

    @Test
    fun unitsReachTheOutputInOrderAfterItsStart() {
        val (_, s) = up()
        val key = H264Forge.keyframe(500, 1000)
        val p = ByteBuffer.allocate(21 + key.size).putLong(1).putLong(5).put(1).putInt(key.size).put(key).array()
        synchronized(s.conn.output) { Frames.write(s.conn.output, VideoWire.UNIT, p) }
        waitFor("the unit") { "unit 1" in outputs }
        assertEquals("started 500x1000", outputs.first())
    }

    @Test
    fun aForgedKeyframeNeverReachesTheOutputAndCostsARedial() {
        val (_, s) = up()
        val key = H264Forge.keyframe(1920, 1080)
        val p = ByteBuffer.allocate(21 + key.size).putLong(1).putLong(5).put(1).putInt(key.size).put(key).array()
        synchronized(s.conn.output) { Frames.write(s.conn.output, VideoWire.UNIT, p) }
        assertNotNull(stream())
        assertFalse("unit 1" in outputs)
    }

    @Test
    fun aDroppedLinkRedialsAndLeavesTheWindow() {
        val (_, s) = up()
        s.conn.output.close()
        val again = stream()
        assertEquals(Wire.STREAM_VIDEO, again.hello.getString("stream"))
        assertEquals(1, backend.stripWindows.value.size)
    }

    @Test
    fun aRedialedStreamIsToldTheModifiersAgain() {
        val (_, s) = up()
        backend.modifiers.tell(Video.WINDOW, GuiWire.MOD_CAPS)
        s.conn.output.close()
        stream().nextJson("keyboard-layout")
        assertNotNull(backend.modifiers.tellChanged(Video.WINDOW, GuiWire.MOD_CAPS))
    }

    @Test
    fun endedIsNotRedialed() {
        val (a, s) = up()
        val before = a.connections.get()
        s.json("""{"type":"ended"}""")
        waitFor("the window to go") { backend.stripWindows.value.isEmpty() }
        s.conn.output.close()
        assertNoStream(a, before)
        assertTrue(backend.windowTitles().isEmpty())
    }

    /** A bridge that said `ended` and hung up, which a write hears of before that was read. */
    private class HungUp(answer: String) : AgentStream {
        private val written = CountDownLatch(1)
        private val closed = CountDownLatch(1)
        private val sent = ByteArrayOutputStream().apply {
            write("$answer\n".toByteArray())
            Frames.write(this, GuiWire.JSON, """{"type":"ended"}""".toByteArray())
        }.toByteArray()

        override val input = object : InputStream() {
            private val answerEnd = answer.length + 1
            private var at = 0

            override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 0xff }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (at == answerEnd) {
                    written.await()
                    // Whoever failed to write has its chance to close this first.
                    if (closed.await(200, TimeUnit.MILLISECONDS)) throw IOException("the stream is closed")
                }
                val n = minOf(len, (if (at < answerEnd) answerEnd else sent.size) - at)
                if (n == 0) return -1
                sent.copyInto(b, off, at, at + n)
                at += n
                return n
            }
        }

        override val output = object : OutputStream() {
            private var hello = true

            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

            override fun write(b: ByteArray, off: Int, len: Int) {
                if (hello) {
                    hello = b[off + len - 1] != '\n'.code.toByte()
                    return
                }
                written.countDown()
                throw IOException("broken pipe")
            }
        }

        override fun shutdownOutput() {}
        override fun close() = closed.countDown()
    }

    @Test
    fun endedIsHeardThoughAWriteFailedBeforeItWasRead() {
        val dials = AtomicInteger()
        val answer = """{"type":"hello","version":1,"agent":"fake","width":500,"height":1000,"scale":1.0,"codec":"h264","instance":"i-1"}"""
        backend.start({ HungUp(answer).also { dials.incrementAndGet() } }, false)
        backend.open()
        // The first write is the keyboard layout's, right after the answer.
        viewIs(1000, 2000)
        waitFor("the window to go") { backend.stripWindows.value.isEmpty() }
        Thread.sleep(600)
        assertEquals("a redial", 1, dials.get())
    }

    @Test
    fun aRefusalIsNotRedialedAndItsMessageStays() {
        val a = agent()
        refusals.add(Refusal("the desktop didn't start: no sway", Wire.CODE_UNAVAILABLE))
        backend.start(a.dialer, false)
        backend.open()
        viewIs(1000, 2000)
        waitFor("the refusal") { backend.dump().any { "no sway" in it } }
        assertNoStream(a, 1)
        assertEquals("the window stays to show why", 1, backend.stripWindows.value.size)

        // Opening again dials again.
        backend.open()
        assertNotNull(stream())
    }

    /** Another page or the menu over it has the view report itself again. */
    @Test
    fun aRefusedDesktopIsDialedAgainOnlyWhenAsked() {
        val a = agent()
        refusals.add(Refusal("no sway", Wire.CODE_UNAVAILABLE))
        backend.start(a.dialer, false)
        backend.open()
        viewIs(1000, 2000)
        waitFor("the refusal") { backend.dump().any { "no sway" in it } }
        viewIs(1000, 2000)
        assertNoStream(a, 1)

        backend.tryAgain()
        assertNotNull(stream())
        waitFor("the picture") { backend.dump().any { "message=null" in it } }
    }

    @Test
    fun aPictureThatCantBeDecodedIsTriedAgainOnANewStream() {
        val (_, first) = up()
        cantDecode("no codec")
        assertTrue("its desktop runs on", backend.closeEndsDesktop)
        backend.tryAgain()
        assertFalse(stream() === first)
        waitFor("the picture") { backend.dump().any { "message=null" in it } }
    }

    /** As when the page is left and shown again, which starts another decoder. */
    @Test
    fun aPictureAfterAllTakesTheMessageAway() {
        val (_, stream) = up()
        cantDecode("no codec")
        assertTrue(backend.dump().toString(), backend.dump().any { "no codec" in it })
        cantDecode(null)
        assertTrue(backend.dump().toString(), backend.dump().any { "message=null" in it })

        cantDecode("no codec")
        refusals.add(Refusal("busy", Wire.CODE_UNAVAILABLE))
        stream.conn.output.close()
        waitFor("the refusal") { backend.dump().any { "busy" in it } }
        cantDecode(null)
        assertTrue("the last picture says nothing about the stream", backend.dump().any { "busy" in it })
    }

    /** Closing asks only then, as nothing else ends with the page. */
    @Test
    fun closingEndsADesktopFromItsDialOn() {
        backend.start(agent().dialer, false)
        backend.open()
        assertFalse("no view yet", backend.closeEndsDesktop)
        viewIs(1000, 2000)
        stream()
        assertTrue(backend.closeEndsDesktop)
    }

    /** What refuses a redial leaves the desktop that ran as it was. */
    @Test
    fun aDesktopThatWasReachedRunsOnAfterARefusedRedial() {
        val (a, first) = up()
        refusals.add(Refusal("busy", Wire.CODE_UNAVAILABLE))
        first.conn.output.close()
        waitFor("the refusal") { backend.dump().any { "busy" in it } }
        assertNoStream(a, 2)
        assertTrue(backend.closeEndsDesktop)
        assertEquals("a stop ends it too", 1, backend.windowTitles().size)
        backend.requestClose(Video.WINDOW)
        assertNotNull(stream().nextJson("close"))
        assertFalse(backend.closeEndsDesktop)
        assertTrue(backend.windowTitles().isEmpty())
    }

    @Test
    fun closingADesktopRefusedFromTheStartNeedsNoStream() {
        val a = agent()
        refusals.add(Refusal("no shared codec", Wire.CODE_INVALID))
        backend.start(a.dialer, false)
        backend.open()
        viewIs(1000, 2000)
        waitFor("the refusal") { backend.dump().any { "no shared codec" in it } }
        assertFalse(backend.closeEndsDesktop)
        assertTrue("nor does a stop end one", backend.windowTitles().isEmpty())
        backend.requestClose(Video.WINDOW)
        assertTrue(backend.stripWindows.value.isEmpty())
        assertNoStream(a, 1)
    }

    @Test
    fun closingADesktopNoStreamStartedNeedsNoStream() {
        val a = agent()
        backend.start(a.dialer, false)
        backend.open()
        backend.requestClose(Video.WINDOW)
        assertTrue(backend.stripWindows.value.isEmpty())
        viewIs(1000, 2000)
        assertNoStream(a, 0)
    }

    @Test
    fun closeGoesOnTheStreamAndIsNotRedialed() {
        val (a, s) = up()
        val before = a.connections.get()
        backend.requestClose(Video.WINDOW)
        assertTrue(backend.stripWindows.value.isEmpty())
        assertNotNull(s.nextJson("close"))
        s.conn.output.close()
        assertNoStream(a, before)
    }

    @Test
    fun closeWithNoStreamUpOpensOneToSendIt() {
        val a = agent()
        // A stopped link, on a desktop that was left open: nothing has been dialed.
        backend.start(a.dialer, false)
        backend.open()
        viewIs(1000, 2000)
        val first = stream()
        waitFor("the answer") { backend.ready.value }
        backend.stop(closeWindows = false)
        waitFor("the stream to end") { !backend.ready.value }
        backend.start(a.dialer, false)
        // The redial is on its way or up; either way close reaches a stream.
        backend.requestClose(Video.WINDOW)
        val s = stream()
        assertFalse(s === first)
        assertNotNull(s.nextJson("close"))
    }

    @Test
    fun aCloseWithTheGuestsLinkDownWaitsForIt() {
        val (a, _) = up()
        backend.stop(closeWindows = false)
        backend.requestClose(Video.WINDOW)
        val before = a.connections.get()
        Thread.sleep(300)
        assertEquals(before, a.connections.get())

        backend.start(a.dialer, false)
        assertNotNull(stream().nextJson("close"))
    }

    @Test
    fun leavingAndStoppingWithoutClosingWindowsKeepsItOpen() {
        val (a, _) = up()
        backend.stop(closeWindows = false)
        assertEquals(1, backend.stripWindows.value.size)
        backend.start(a.dialer, false)
        assertNotNull(stream())
    }

    @Test
    fun aStoppedGuestEndsTheWindow() {
        up()
        backend.stop(closeWindows = true)
        assertTrue(backend.stripWindows.value.isEmpty())
    }

    @Test
    fun aViewThatChangesSendsOutputAndDropsPositionsUntilItsAnswer() {
        val (_, s) = up()
        viewIs(2000, 1000)
        val o = s.nextJson("output")
        assertEquals(1000, o.getInt("width"))
        assertEquals(500, o.getInt("height"))

        backend.send(Gui.pointerMotion(Video.WINDOW, 10f, 10f))
        backend.send(Gui.pointerButton(Video.WINDOW, 10f, 10f, GuiWire.BTN_LEFT, false))
        val release = s.next(GuiWire.POINTER_BUTTON)
        assertEquals("a release goes", 0.toByte(), release.payload[16])

        s.json("""{"type":"output","width":1000,"height":500,"scale":1.0}""")
        waitFor("the new size") { "size 1000x500" in outputs }
        backend.send(Gui.pointerMotion(Video.WINDOW, 200f, 100f))
        val at = ByteBuffer.wrap(s.next(GuiWire.POINTER_MOTION).payload)
        assertEquals(100f, at.getFloat(4))
        assertEquals(50f, at.getFloat(8))
    }

    @Test
    fun theSameViewSendsNoOutput() {
        val (_, s) = up()
        viewIs(1000, 2000)
        backend.send(Gui.key(Video.WINDOW, 30, true))
        s.next(GuiWire.KEY)
        assertNull(generateSequence { s.received.poll() }.firstOrNull { it.type == GuiWire.JSON && JSONObject(String(it.payload)).optString("type") == "output" })
    }

    @Test
    fun aViewOutOfSightIsUnseenUntilItIsBack() {
        up()
        backend.windowState(host, WindowState(Video.WINDOW, 1000, 2000, 2f, focused = false, visible = false, maximized = true))
        assertFalse(seen)
        viewIs(1000, 2000)
        assertTrue(seen)
    }

    @Test
    fun aSliverOfAViewKeepsTheDesktopsLayout() {
        val (_, s) = up()
        viewIs(2000, 84)
        backend.send(Gui.key(Video.WINDOW, 30, true))
        s.next(GuiWire.KEY)
        assertNull(generateSequence { s.received.poll() }.firstOrNull { it.type == GuiWire.JSON && JSONObject(String(it.payload)).optString("type") == "output" })
        assertTrue(backend.dump().any { "wanted=StreamAsk(width=500, height=1000" in it })
    }

    @Test
    fun itsOneWindowHasNoLauncherNoMoveAndNoTouchUnlessAnswered() {
        assertNull(backend.launcher)
        assertFalse(backend.canMoveOut)
        assertFalse(backend.drawsCursor)
        assertEquals(InputMode.POINTER, backend.inputMode(Video.WINDOW))
        assertEquals(Protocol.FEATURES[Wire.FEATURE_VIDEO], Wire.FEATURE_VIDEO_VERSION)
    }
}
