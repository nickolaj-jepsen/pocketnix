package dev.nickolaj.pocketnix.files

import android.content.ClipData
import dev.nickolaj.pocketnix.agent.FakeAgent
import dev.nickolaj.pocketnix.agent.FakeConn
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.Feature
import dev.nickolaj.pocketnix.core.FeatureHarness
import dev.nickolaj.pocketnix.core.FeatureHost
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [ClipboardFeature] keeps the guest's clipboard and Android's in step while attached. */
class ClipboardFeatureTest {
    private val harness = FeatureHarness()
    private val agents = mutableListOf<FakeAgent>()
    private val requests = LinkedBlockingQueue<JSONObject>()

    @After
    fun tearDown() {
        harness.close()
        agents.forEach { it.close() }
    }

    /** Android's clipboard: records the copies put on it, and holds [pasted] for a guest paste. */
    private class Clipboard(private val pasted: String? = null) : PhoneClipboard {
        val log = LinkedBlockingQueue<String>()

        /** What the next clip seen on focus offers the guest. */
        @Volatile var snapshot: ClipSnapshot? = null

        override fun seen(clip: ClipData): ClipSnapshot? = snapshot

        override fun putText(label: String, text: String, sensitive: Boolean) = log.put("text $text sensitive=$sensitive")

        override fun putData(label: String, mime: String, sensitive: Boolean, fill: (OutputStream) -> Unit) {
            val out = ByteArrayOutputStream()
            fill(out)
            log.put("data $mime ${out.toByteArray().decodeToString()}")
        }

        override fun <T> withData(mime: String, send: (size: Long, input: InputStream) -> T): T {
            val bytes = pasted?.toByteArray() ?: throw IOException("nothing to paste")
            return send(bytes.size.toLong(), bytes.inputStream())
        }

        fun next(): String? = log.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS)
    }

    /**
     * An agent whose control stream sends [pushes], then answers every
     * request; its save and share streams go to [streams].
     */
    private fun agent(pushes: List<JSONObject>, answer: (JSONObject) -> Map<String, Any> = { emptyMap() }, streams: (FakeConn) -> Unit = {}) = FakeAgent(answer = answer) { c ->
        when (c.hello.optString("stream")) {
            Wire.STREAM_CONTROL -> {
                pushes.forEach(c::send)
                while (true) {
                    val req = c.readJson() ?: break
                    if (req.optString("type") != Wire.TYPE_PING) requests.put(req)
                    if (req.has("id")) c.send(JSONObject().put("type", req.optString("type")).put("id", req.getInt("id")))
                }
            }

            else -> streams(c)
        }
    }.also { agents += it }

    private class AttachSeen : Feature {
        override val id = "attach-seen"

        @Volatile var seen = false

        override fun attach(host: FeatureHost, scope: CoroutineScope) {
            seen = true
        }

        override fun detach(closeWindows: Boolean) {}
    }

    private fun nextRequest(): JSONObject? = requests.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS)

    @Test
    fun aGuestCopyReachesTheClipboardAndIsNotHandedBack() {
        val clipboard = Clipboard()
        val feature = ClipboardFeature(clipboard, "test")
        harness.start(agent(listOf(JSONObject().put("type", Wire.TYPE_GUEST_CLIPBOARD).put("text", "hello").put("sensitive", true))).dialer, listOf(feature))
        assertEquals("text hello sensitive=true", clipboard.next())
        // The push's handler has finished once the host's thread is past it.
        harness.onHost {}

        feature.offer(ClipSnapshot("hello", listOf("text/plain"), 1))
        feature.offer(ClipSnapshot("from android", listOf("text/plain"), 2))
        val sent = nextRequest()!!
        assertEquals(Wire.TYPE_SET_CLIPBOARD, sent.getString("type"))
        assertEquals("from android", sent.getString("text"))
    }

    @Test
    fun aClipSeenOnFocusIsOfferedUnlessItIsAGuestCopyComingBack() {
        val clip = ClipData(null, arrayOf("text/plain"), ClipData.Item("ignored"))
        val clipboard = Clipboard()
        val feature = ClipboardFeature(clipboard, "test")
        // The host attaches in list order, so this one's attach means the clipboard's is done: a link up doesn't.
        val attached = AttachSeen()
        harness.start(agent(emptyList()).dialer, listOf(feature, attached))
        harness.awaitTrue("the feature's attach") { attached.seen }

        feature.clipboardSeen(clip)
        clipboard.snapshot = ClipSnapshot("from android", listOf("text/plain"), 1)
        feature.clipboardSeen(clip)
        assertEquals("from android", nextRequest()!!.getString("text"))
        assertNull(requests.poll())
    }

    @Test
    fun aTypedGuestCopyIsFetchedOntoTheClipboard() {
        val clipboard = Clipboard()
        val push = JSONObject().put("type", Wire.TYPE_GUEST_CLIPBOARD_DATA).put("ref", "c1").put("mime", "image/png").put("size", 4)
        val agent = agent(listOf(push), answer = { h -> if (h.optString("stream") == Wire.STREAM_SAVE) mapOf("name" to "clip", "size" to 4) else emptyMap() }) { c ->
            c.output.write("png!".toByteArray())
            c.output.flush()
            c.readJson()
        }
        harness.start(agent.dialer, listOf(ClipboardFeature(clipboard, "test")))
        assertEquals("data image/png png!", clipboard.next())
    }

    @Test
    fun aGuestPasteGetsTheClipboardsData() {
        val shared = LinkedBlockingQueue<String>()
        val push = JSONObject().put("type", Wire.TYPE_CLIPBOARD_REQUEST).put("ref", "p1").put("mime", "text/*")
        val agent = agent(listOf(push)) { c ->
            if (c.hello.optString("stream") != Wire.STREAM_SHARE) return@agent
            val bytes = c.input.readNBytes(c.hello.getInt("size"))
            c.send(JSONObject().put("type", Wire.TYPE_DONE))
            shared.put("${c.hello.optString("ref")} ${bytes.decodeToString()}")
        }
        harness.start(agent.dialer, listOf(ClipboardFeature(Clipboard(pasted = "from android"), "test")))
        assertEquals("p1 from android", shared.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS))
    }

    @Test
    fun aStopEndsATypedCopyStillUnderWay() {
        val clipboard = Clipboard()
        val ended = CountDownLatch(1)
        val started = CountDownLatch(1)
        val push = JSONObject().put("type", Wire.TYPE_GUEST_CLIPBOARD_DATA).put("ref", "c1").put("mime", "image/png").put("size", 10)
        val agent = agent(listOf(push), answer = { mapOf("size" to 10) }) { c ->
            // Two of its ten bytes, and the rest never comes.
            c.output.write(byteArrayOf(1, 2))
            c.output.flush()
            started.countDown()
            while (c.input.read() >= 0) Unit
            ended.countDown()
        }
        harness.start(agent.dialer, listOf(ClipboardFeature(clipboard, "test")))
        assertTrue("the copy's stream opened", started.await(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS))

        harness.running.value = false
        assertTrue("the copy's stream ended", ended.await(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS))
        assertTrue("nothing reached the clipboard", clipboard.log.isEmpty())
    }
}
