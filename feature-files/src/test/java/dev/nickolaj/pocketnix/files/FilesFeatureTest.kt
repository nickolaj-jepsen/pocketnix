package dev.nickolaj.pocketnix.files

import android.app.Activity
import dev.nickolaj.pocketnix.agent.FakeAgent
import dev.nickolaj.pocketnix.agent.FakeConn
import dev.nickolaj.pocketnix.agent.Frames
import dev.nickolaj.pocketnix.agent.GuestFiles
import dev.nickolaj.pocketnix.agent.Protocol
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.AppForeground
import dev.nickolaj.pocketnix.core.FeatureHarness
import dev.nickolaj.pocketnix.core.GuestRecord
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [FilesFeature] serves the file provider's streams and the guest's opens while attached. */
class FilesFeatureTest {
    private val harness = FeatureHarness()
    private val agents = mutableListOf<FakeAgent>()

    @After
    fun tearDown() {
        harness.close()
        agents.forEach { it.close() }
    }

    // Stand-ins: a guest window's activity runs in a task of its own, so the terminal screen is stopped behind it.
    private class GuestWindow : Activity()
    private class Terminal : Activity()

    /** Records what it is asked to start. */
    private class Starts : Starter {
        val log = LinkedBlockingQueue<String>()
        override fun start(intent: IntentOf): Boolean = log.add("start")
        override fun notice(title: String, body: String, intent: IntentOf) = log.put("notice $title")
        override fun startChosen(intent: IntentOf, what: String) = log.put("chosen")
        fun next(): String? = log.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS)
    }

    /** Counts the documents root's changes. */
    private class Roots : FilesPhone {
        val changes = AtomicInteger()
        override fun rootsChanged() {
            changes.incrementAndGet()
        }
        override fun retryUploads(guest: GuestRecord, files: GuestFiles) {}
    }

    private fun feature(foreground: StateFlow<Boolean> = MutableStateFlow(true), starts: Starter = Starts(), roots: FilesPhone = Roots()) = FilesFeature(Opens(foreground, starts, { "desk" }) { "Desk" }, "test", roots)

    /** An agent whose control stream sends [pushes] and whose file streams go to [file]. */
    private fun agent(features: Map<String, Int> = Protocol.FEATURES, size: Int = 0, pushes: List<JSONObject> = emptyList(), file: (FakeConn) -> Unit = {}) = FakeAgent(
        features = features,
        answer = { h -> if (h.optString("op") == "open") mapOf("file" to JSONObject().put("size", size)) else emptyMap() }
    ) { c ->
        when (c.hello.optString("stream")) {
            Wire.STREAM_CONTROL -> {
                pushes.forEach(c::send)
                while (c.readJson() != null) Unit
            }

            Wire.STREAM_FILE -> file(c)
        }
    }.also { agents += it }

    private val content = "hello ranged world".toByteArray()
    private val ended = CountDownLatch(1)

    // Answers ranged reads as go/internal/agent's FileOpen stream does, until the app closes it.
    private fun rangedAgent() = agent(size = content.size) { c ->
        while (true) {
            val f = Frames.read(c.input) ?: break
            if (f.type != Frames.FILE_READ) continue
            val req = ByteBuffer.wrap(f.payload)
            val from = req.getLong().toInt()
            Frames.write(c.output, Frames.FILE_OK, content.copyOfRange(from, minOf(content.size, from + req.getInt())))
        }
        ended.countDown()
    }

    /** The link goes and the guest still runs, as when the agent exits first in a graceful stop. */
    private fun dropLink(feature: FilesFeature) {
        harness.control.stop()
        harness.awaitTrue("the drop's detach") { feature.files() == null }
    }

    @Test
    fun aRangedReadThroughTheProviderPathGetsItsRangeAndAStopAfterALinkDropClosesTheFile() {
        val agent = rangedAgent()
        val feature = feature()
        harness.start(agent.dialer, listOf(feature))
        harness.awaitTrue("the files") { feature.files() != null }

        val file = feature.files()!!.openRanged("notes.txt", "r")!!
        val got = ByteArray(6)
        assertEquals(6, file.read(6, got, 0, got.size))
        assertEquals("ranged", got.decodeToString())

        dropLink(feature)
        assertEquals("a link drop leaves it open", 6, file.read(0, got, 0, got.size))
        assertEquals("hello ", got.decodeToString())

        harness.running.value = false
        assertTrue("the open file's stream ended", ended.await(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS))
    }

    @Test
    fun aStopClosesAFileOpenedBeforeALinkDropAndAReconnect() {
        val agent = rangedAgent()
        val feature = feature()
        harness.start(agent.dialer, listOf(feature))
        harness.awaitTrue("the files") { feature.files() != null }
        feature.files()!!.openRanged("notes.txt", "r")!!

        dropLink(feature)
        harness.control.start(agent.dialer)
        harness.awaitTrue("the reconnect's attach") { feature.files() != null }

        harness.running.value = false
        assertTrue("the open file's stream ended", ended.await(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS))
    }

    @Test
    fun anAgentWithoutTheFilesFeatureHasNoFiles() {
        val agent = agent(features = Protocol.FEATURES - Wire.FEATURE_FILES)
        val roots = Roots()
        val feature = feature(roots = roots)
        harness.start(agent.dialer, listOf(feature))
        harness.awaitTrue("the roots to change") { roots.changes.get() > 0 }
        assertNull(feature.files())
        assertEquals(1, agent.connections.get())
    }

    @Test
    fun aGuestOpenWhileAGuestWindowIsInFrontStartsTheChooser() {
        // A GUI window in front: the app is visible though its terminal tabs aren't shown.
        val foreground = AppForeground()
        val terminal = Terminal()
        foreground.onActivityStarted(terminal)
        foreground.onActivityStarted(GuestWindow())
        foreground.onActivityStopped(terminal)
        val starts = Starts()
        val agent = agent(pushes = listOf(JSONObject().put("type", Wire.TYPE_OPEN).put("url", "https://example.org")))
        harness.start(agent.dialer, listOf(feature(foreground.visible, starts)))
        assertEquals("start", starts.next())
    }

    @Test
    fun aGuestOpenWhileTheAppIsHiddenPostsANotice() {
        val starts = Starts()
        val agent = agent(pushes = listOf(JSONObject().put("type", Wire.TYPE_PICK).put("ref", "r1")))
        harness.start(agent.dialer, listOf(feature(AppForeground().visible, starts)))
        assertEquals("notice Pick files for Desk", starts.next())
    }
}
