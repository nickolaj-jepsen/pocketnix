package dev.nickolaj.pocketnix.gui

import android.content.ContextWrapper
import android.content.res.Resources
import android.hardware.HardwareBuffer
import android.hardware.SyncFence
import android.util.DisplayMetrics
import dev.nickolaj.pocketnix.agent.FakeAgent
import dev.nickolaj.pocketnix.agent.FakeConn
import dev.nickolaj.pocketnix.agent.Frames
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.gui.H264Forge.IDR
import dev.nickolaj.pocketnix.gui.H264Forge.PPS
import dev.nickolaj.pocketnix.gui.H264Forge.SLICE
import dev.nickolaj.pocketnix.gui.H264Forge.sps
import dev.nickolaj.pocketnix.gui.H264Forge.unit
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Per-window video in a real [GuiSession] (gui-protocol.md, Video commits),
 * its decoders faked at their factory: a surface it can't decode goes back
 * to pixels and keeps drawing, and a forged unit never reaches a decoder.
 */
class PerWindowFallbackTest {
    private val files = Files.createTempDirectory("per-window").toFile()
    private val sessions = ArrayList<GuiSession>()
    private val agents = ArrayList<FakeAgent>()

    @After
    fun tearDown() {
        for (s in sessions) {
            s.stop(closeWindows = true)
            s.close()
        }
        for (a in agents) a.close()
        files.deleteRecursively()
    }

    /** What's left of a phone in JVM tests: system services are null there, and a Handler runs nothing. */
    private class PhoneContext(private val files: File) : ContextWrapper(null) {
        override fun getFilesDir(): File = files

        @Suppress("DEPRECATION")
        override fun getResources(): Resources = object : Resources(null, null, null) {
            override fun getDisplayMetrics() = DisplayMetrics()
        }
    }

    private object NoOverrides : OverrideStore {
        override fun load(): Map<String, AppOverride> = emptyMap()
        override fun save(app: String, o: AppOverride?) {}
    }

    private class FakeDecoder(val width: Int, val height: Int, val show: (Picture) -> Unit, val died: (String) -> Unit) : SurfaceDecoder {
        /** The seqs of the units queued. */
        val units = LinkedBlockingQueue<Int>()

        @Volatile var released = false

        /** Whether it takes another unit, as a real one past its [UnitBacklog]'s bound doesn't. */
        @Volatile var takes = true

        override fun queue(seq: Int, unit: ByteArray): Boolean {
            if (!takes) return false
            units.add(seq)
            return true
        }

        override fun release() {
            released = true
        }

        fun nextUnit(): Int = checkNotNull(units.poll(TIMEOUT_S, TimeUnit.SECONDS)) { "no unit" }
    }

    /** As many instances as [maxInstances]; past [makes] decoders, none can be made, as when other apps hold them. */
    private class FakeDecoders(override val maxInstances: Int, private val makes: Int = Int.MAX_VALUE) : SurfaceDecoders {
        val made = CopyOnWriteArrayList<FakeDecoder>()

        override fun create(width: Int, height: Int, show: (Picture) -> Unit, died: (String) -> Unit): SurfaceDecoder {
            check(made.size < makes) { "no decoder instance left" }
            return FakeDecoder(width, height, show, died).also { made += it }
        }
    }

    /** A compositor on a fake agent: what the app says on each connection, and when it hangs up. */
    private inner class Compositor {
        val hellos = LinkedBlockingQueue<JSONObject>()
        val conns = LinkedBlockingQueue<FakeConn>()

        /** The app's video-* messages. */
        val asked = LinkedBlockingQueue<JSONObject>()
        val hungUp = LinkedBlockingQueue<Unit>()

        val agent = FakeAgent { c ->
            try {
                hellos.put(JSONObject(String(checkNotNull(Frames.read(c.input)).payload)))
                conns.put(c)
                while (true) {
                    val f = Frames.read(c.input) ?: break
                    if (f.type != GuiWire.JSON) continue
                    val o = JSONObject(String(f.payload))
                    if (o.getString("type").startsWith("video-")) asked.put(o)
                }
            } catch (_: IOException) {
            }
            hungUp.put(Unit)
        }.also { agents += it }

        // One per connection: seqs rise across every commit sent on it.
        private val frames = CompositorFrames()

        fun hello(): JSONObject = checkNotNull(hellos.poll(TIMEOUT_S, TimeUnit.SECONDS)) { "no hello" }

        /** Sends what [build] adds to this connection's frames. */
        fun send(build: CompositorFrames.() -> Unit) {
            val c = checkNotNull(conns.peek() ?: conns.poll(TIMEOUT_S, TimeUnit.SECONDS)?.also { conns.put(it) }) { "no connection" }
            frames.out.reset()
            frames.build()
            c.output.write(frames.bytes())
            c.output.flush()
        }

        /** A window with [surfaces], the first its root. */
        fun window(vararg surfaces: Int) = send {
            hello("i-1").toplevel(WINDOW, "noise")
            for (s in surfaces) if (s == WINDOW) surface(s, WINDOW) else surface(s, WINDOW, role = "subsurface", parent = WINDOW)
            ready()
        }

        fun nextAsked(): JSONObject = checkNotNull(asked.poll(TIMEOUT_S, TimeUnit.SECONDS)) { "the app asked nothing" }

        fun awaitHangUp() = checkNotNull(hungUp.poll(TIMEOUT_S, TimeUnit.SECONDS)) { "the app kept the connection" }
    }

    private fun session(decoders: SurfaceDecoders, compositor: Compositor, video: Boolean = true): GuiSession {
        val s = GuiSession(PhoneContext(files), "test", { GuestRecord.Local("test", "avf") }, NoOverrides, decoders, { JavaUnpacker })
        sessions += s
        s.videoEncoding = video
        s.start(compositor.agent.dialer, hashes = false)
        return s
    }

    private fun keyframe(width: Int = W, height: Int = H) = unit(sps(width, height), PPS, IDR)

    private fun delta() = unit(SLICE)

    private fun surfaceStats(s: GuiSession, id: Int): JSONObject {
        val surfaces = s.stats().getJSONArray("windows").getJSONObject(0).getJSONArray("surfaces")
        return (0 until surfaces.length()).map { surfaces.getJSONObject(it) }.first { it.getLong("id") == id.toLong() }
    }

    private fun videoCommits(): Long = GuiStats.json().getJSONObject("counters").optLong("videoCommits")

    @Test
    fun theHelloOffersAtMostFourDecoders() {
        for ((instances, offered) in listOf(16 to 4, 2 to 2)) {
            val c = Compositor()
            session(FakeDecoders(instances), c)
            val hello = c.hello()
            assertEquals("$instances instances", offered, hello.getInt("videoSurfaces"))
            assertEquals("h264", hello.getJSONArray("videoCodecs").getString(0))
        }
        val off = Compositor()
        session(FakeDecoders(16), off, video = false)
        assertFalse(off.hello().has("videoSurfaces"))
    }

    @Test
    fun pastTheLimitTheAppAsksForPixelsAndKeepsDrawing() {
        val c = Compositor()
        val decoders = FakeDecoders(maxInstances = 2)
        val s = session(decoders, c)
        c.hello()
        val before = videoCommits()
        c.window(1, 2, 3)
        c.send {
            video(1, WINDOW, W, H, keyframe(), full = true)
            video(2, WINDOW, W, H, keyframe(), full = true)
            video(3, WINDOW, W, H, keyframe(), full = true)
        }
        val asked = c.nextAsked()
        assertEquals("video-pixels", asked.getString("type"))
        assertEquals(3L, asked.getLong("surface"))
        // A unit that crossed the request, then the pixels it asked for, then more.
        c.send {
            video(3, WINDOW, W, H, delta(), full = false)
            full(3, WINDOW, W, H, ByteArray(W * H * 4) { 7 })
            commit(3, WINDOW, W, H, listOf(intArrayOf(0, 0, 4, 4)), ByteArray(4 * 4 * 4) { 9 })
            video(1, WINDOW, W, H, delta(), full = false)
        }
        val first = decoders.made[0]
        first.nextUnit()
        first.nextUnit()
        assertEquals(2, decoders.made.size)
        assertEquals(1, decoders.made[1].units.size)
        assertEquals(W, surfaceStats(s, 3).getInt("width"))
        assertFalse(surfaceStats(s, 3).getBoolean("video"))
        assertTrue(surfaceStats(s, 1).getBoolean("video"))
        // [GuiSession] counts a group after queueing its units, so the count can trail the unit waited on.
        awaitTrue("five video commits counted") { videoCommits() - before >= 5L }
        assertEquals(5L, videoCommits() - before)

        // Leaving video frees a decoder.
        c.send {
            full(2, WINDOW, W, H, ByteArray(W * H * 4))
            video(1, WINDOW, W, H, delta(), full = false)
        }
        first.nextUnit()
        assertTrue(decoders.made[1].released)
        assertFalse(first.released)
    }

    @Test
    fun aDecoderThatDiesFallsBackToPixels() {
        val c = Compositor()
        val decoders = FakeDecoders(maxInstances = 4)
        val s = session(decoders, c)
        c.hello()
        c.window(1, 2)
        c.send { video(1, WINDOW, W, H, keyframe(), full = true) }
        val dying = waitForDecoder(decoders)
        dying.nextUnit()
        dying.died("a hardware error")
        val asked = c.nextAsked()
        assertEquals("video-pixels", asked.getString("type"))
        assertEquals(1L, asked.getLong("surface"))
        assertTrue(dying.released)
        c.send {
            video(1, WINDOW, W, H, delta(), full = false)
            full(1, WINDOW, W, H, ByteArray(W * H * 4) { 5 })
            commit(1, WINDOW, W, H, listOf(intArrayOf(1, 1, 2, 2)), ByteArray(2 * 2 * 4) { 6 })
            video(2, WINDOW, W, H, keyframe(), full = true)
        }
        waitForDecoder(decoders, 1).nextUnit()
        assertTrue("the dead decoder got nothing more", dying.units.isEmpty())
        assertFalse(surfaceStats(s, 1).getBoolean("video"))
        assertEquals(W, surfaceStats(s, 1).getInt("width"))
    }

    @Test
    fun aDecoderThatCantBeMadeFallsBack() {
        val c = Compositor()
        session(FakeDecoders(maxInstances = 4, makes = 0), c)
        c.hello()
        c.window(1)
        c.send { video(1, WINDOW, W, H, keyframe(), full = true) }
        val asked = c.nextAsked()
        assertEquals("video-pixels", asked.getString("type"))
        assertEquals(1L, asked.getLong("surface"))
    }

    @Test
    fun anOddSideIsPadding() {
        val c = Compositor()
        val decoders = FakeDecoders(maxInstances = 4)
        session(decoders, c)
        c.hello()
        c.window(1)
        c.send { video(1, WINDOW, W - 1, H - 1, keyframe(W, H), full = true) }
        val d = waitForDecoder(decoders)
        d.nextUnit()
        assertEquals(W to H, d.width to d.height)
    }

    /** Each closes the connection, for the refusal its token names, and no decoder sees it. */
    @Test
    fun forgedUnitsNeverReachADecoder() {
        class Forged(val unit: ByteArray, val token: String, val surface: Int = 1)
        val forged = mapOf(
            "a wrong size" to Forged(unit(sps(1920, 1080), PPS, IDR), "1920x1080"),
            "a large coded size cropped small" to Forged(unit(sps(W, H, extraMbs = 256), PPS, IDR), "cropped"),
            "4:4:4" to Forged(unit(sps(W, H, chroma = 3), PPS, IDR), "chroma_format_idc"),
            // The state's check: a decoder fed before it would take this.
            "a good unit for an unknown surface" to Forged(keyframe(), "unknown surface", surface = 9)
        )
        for ((name, f) in forged) {
            val c = Compositor()
            val decoders = FakeDecoders(maxInstances = 4)
            val s = session(decoders, c)
            c.hello()
            c.window(1)
            c.send { video(f.surface, WINDOW, W, H, f.unit, full = true) }
            c.awaitHangUp()
            assertRefused(name, s, f.token)
            assertEquals(name, 0, decoders.made.size)
        }

        val c = Compositor()
        val decoders = FakeDecoders(maxInstances = 4)
        val s = session(decoders, c)
        c.hello()
        c.window(1)
        c.send {
            video(1, WINDOW, W, H, keyframe(), full = true)
            video(1, WINDOW, W, H, unit(sps(W, H), SLICE), full = false)
        }
        c.awaitHangUp()
        assertRefused("an SPS in a non-FULL commit", s, "SPS")
        val d = waitForDecoder(decoders)
        assertNotNull("the keyframe", d.units.poll())
        assertTrue("an SPS in a non-FULL commit", d.units.isEmpty())
    }

    /** [s]'s connection ended in a protocol error naming [token]. */
    private fun assertRefused(what: String, s: GuiSession, token: String) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_S)
        while (s.lastError == null) {
            check(System.nanoTime() < deadline) { "$what: no error" }
            Thread.sleep(10)
        }
        val e = s.lastError
        assertTrue("$what: $e", e is GuiProtocolException && e.message.orEmpty().contains(token))
    }

    @Test
    fun aStoppedLinksLateDisconnectLeavesTheNextConnectionsDecoders() {
        val c = Compositor()
        val decoders = FakeDecoders(maxInstances = 4)
        val s = session(decoders, c)
        c.hello()
        c.window(1)
        c.send { video(1, WINDOW, W, H, keyframe(), full = true) }
        val d = waitForDecoder(decoders)
        d.nextUnit()
        s.disconnected(null)
        assertFalse(d.released)
        c.send { video(1, WINDOW, W, H, delta(), full = false) }
        d.nextUnit()
    }

    @Test
    fun aDeltaWithoutADecoderAsksForPixels() {
        val v = Video(FakeDecoders(maxInstances = 4))
        v.video.applied(videoCommit(1, W, H, full = true), 0)
        v.video.reset()
        v.video.applied(videoCommit(1, W, H, full = false), 0)
        assertEquals(listOf(1L), v.pixelsAsked())
    }

    @Test
    fun aClosedVideoMakesNoDecoderUntilItOpens() {
        val decoders = FakeDecoders(maxInstances = 4)
        val v = Video(decoders)
        v.video.applied(videoCommit(1, W, H, full = true), 0)
        val first = decoders.made.single()
        v.video.close()
        assertTrue(first.released)
        v.video.applied(videoCommit(2, W, H, full = true), 0)
        assertEquals(1, decoders.made.size)
        assertEquals(0, v.video.running)
        assertEquals(emptyList<Long>(), v.pixelsAsked())
        v.video.open()
        v.video.applied(videoCommit(2, W, H, full = true), 0)
        assertEquals(2, decoders.made.size)
        assertEquals(1, v.video.running)
    }

    /** A stopped link's thread can still be inside a message once the next link has connected. */
    @Test
    fun aCommitFromAnotherThreadThanTheOpenersMakesNoDecoder() {
        val decoders = FakeDecoders(maxInstances = 4)
        val v = Video(decoders)
        v.video.open()
        thread { v.video.applied(videoCommit(1, W, H, full = true), 0) }.join()
        assertEquals(0, decoders.made.size)
        v.video.applied(videoCommit(1, W, H, full = true), 0)
        assertEquals(1, decoders.made.size)
    }

    @Test
    fun aDecoderThatFallsBehindIsReleasedForPixels() {
        val decoders = FakeDecoders(maxInstances = 4)
        val v = Video(decoders)
        v.video.applied(videoCommit(1, W, H, full = true), 0)
        val d = decoders.made.single()
        d.takes = false
        v.video.applied(videoCommit(1, W, H, full = false), 0)
        assertTrue(d.released)
        assertEquals(listOf(1L), v.pixelsAsked())
        assertEquals(0, v.video.running)
    }

    @Test
    fun aBacklogHoldsAtMostItsBound() {
        val units = UnitBacklog()
        repeat(UnitBacklog.MAX_UNITS) { assertTrue("unit $it", units.admit(1)) }
        assertFalse("past the units", units.admit(1))
        units.done(1)
        assertTrue(units.admit(1))

        val bytes = UnitBacklog()
        assertTrue(bytes.admit(GuiWire.MAX_VIDEO_COMMIT))
        assertFalse("past the bytes", bytes.admit(1))
        bytes.done(GuiWire.MAX_VIDEO_COMMIT)
        assertTrue(bytes.admit(1))
    }

    /** Two full-screen windows on the target phone decode; a third, with instances to spare, gets pixels. */
    @Test
    fun decodedPixelsHaveABudget() {
        val decoders = FakeDecoders(maxInstances = 4)
        val v = Video(decoders)
        for (s in 1..3) v.video.applied(videoCommit(s, 1344, 2992, full = true), 0)
        assertEquals(2, decoders.made.size)
        assertEquals(listOf(3L), v.pixelsAsked())
        // A small one still fits beside them.
        v.video.applied(videoCommit(4, W, H, full = true), 0)
        assertEquals(3, decoders.made.size)
    }

    @Test
    fun aSurfaceAskedForPixelsStaysInPixels() {
        val decoders = FakeDecoders(maxInstances = 1)
        val v = Video(decoders)
        v.video.applied(videoCommit(1, W, H, full = true), 0)
        v.video.applied(videoCommit(2, W, H, full = true), 0)
        assertEquals(listOf(2L), v.pixelsAsked())
        // Its pixels, then a keyframe the compositor may have sent before it read the request: asked again, once.
        v.video.applied(pixelCommit(2, W, H), 0)
        v.video.applied(videoCommit(2, W, H, full = true), 0)
        v.video.applied(videoCommit(2, W, H, full = false), 0)
        v.video.applied(videoCommit(2, W, H, full = true), 0)
        assertEquals(listOf(2L, 2L), v.pixelsAsked())
        // A decoder to spare doesn't bring it back.
        v.video.applied(pixelCommit(1, W, H), 0)
        v.video.applied(pixelCommit(2, W, H), 0)
        v.video.applied(videoCommit(2, W, H, full = true), 0)
        assertEquals(1, decoders.made.size)
        // Forgotten, it may decode again.
        v.video.forget(listOf(2))
        v.video.applied(videoCommit(2, W, H, full = true), 0)
        assertEquals(2, decoders.made.size)
    }

    @Test
    fun aPictureShowsOnlyFromItsSurfacesDecoder() {
        val decoders = FakeDecoders(maxInstances = 4)
        val v = Video(decoders)
        v.video.applied(videoCommit(1, W, H, full = true), 0)
        val old = decoders.made.single()
        v.video.applied(videoCommit(1, W * 2, H, full = true), 0)
        val new = decoders.made[1]
        val late = FakePicture()
        old.show(late)
        assertTrue("the old decoder's picture went back", late.released)
        new.show(FakePicture())
        val (decoder, _) = v.shown.single()
        assertTrue(v.video.shows(1, decoder, W * 2, H))
        assertFalse("a commit of another size, applied before its decoder", v.video.shows(1, decoder, W * 4, H))

        v.video.reset()
        val afterReset = FakePicture()
        new.show(afterReset)
        assertTrue(afterReset.released)
        assertFalse(v.video.shows(1, decoder, W * 2, H))
    }

    private class FakePicture : Picture {
        override val buffer: HardwareBuffer get() = error("no buffer on the JVM")
        override val fence: SyncFence? get() = null

        @Volatile var released = false

        override fun release(released: SyncFence?) {
            this.released = true
        }
    }

    /** A [WindowVideo] alone: what it sends, and the pictures it would show, as (decoder, picture). */
    private class Video(decoders: SurfaceDecoders) {
        val sent = CopyOnWriteArrayList<ByteArray>()
        val shown = CopyOnWriteArrayList<Pair<Long, Picture>>()
        val video = WindowVideo(decoders, { sent += it }, { _, _, decoder, p -> shown += decoder to p })

        /** The surfaces `video-pixels` named, in order. */
        fun pixelsAsked(): List<Long> = sent.map { JSONObject(String(checkNotNull(Frames.read(ByteArrayInputStream(it))).payload)) }
            .filter { it.getString("type") == "video-pixels" }
            .map { it.getLong("surface") }
    }

    private var seq = 0

    private fun commit(surface: Int, width: Int, height: Int, flags: Int, encoding: Int, data: ByteArray) = Commit(flags, surface, WINDOW, ++seq, 0, 2, encoding, 0, 0, 0, width, height, width, height, 0, 0, width, height, 0, intArrayOf(0, 0, width, height), data, 0)

    private fun videoCommit(surface: Int, width: Int, height: Int, full: Boolean) = commit(surface, width, height, GuiWire.FLAG_BUFFER or (if (full) GuiWire.FLAG_FULL else 0), GuiWire.ENCODING_VIDEO, if (full) keyframe(even(width), even(height)) else delta())

    private fun pixelCommit(surface: Int, width: Int, height: Int) = commit(surface, width, height, GuiWire.FLAG_BUFFER or GuiWire.FLAG_FULL, 0, ByteArray(width * height * 4))

    /** The [index]th decoder made, once it is. */
    private fun waitForDecoder(decoders: FakeDecoders, index: Int = 0): FakeDecoder {
        awaitTrue("decoder $index") { decoders.made.size > index }
        return decoders.made[index]
    }

    private fun awaitTrue(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_S)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "timed out waiting for $what" }
            Thread.sleep(10)
        }
    }

    private companion object {
        const val TIMEOUT_S = 5L
        const val WINDOW = 1
        const val W = 64
        const val H = 32
    }
}
