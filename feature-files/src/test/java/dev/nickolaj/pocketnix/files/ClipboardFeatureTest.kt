package dev.nickolaj.pocketnix.files

import android.content.ClipData
import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.agent.FakeAgent
import dev.nickolaj.pocketnix.agent.FakeConn
import dev.nickolaj.pocketnix.agent.Protocol
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.EngineCapabilities
import dev.nickolaj.pocketnix.core.Feature
import dev.nickolaj.pocketnix.core.FeatureHarness
import dev.nickolaj.pocketnix.core.FeatureHost
import dev.nickolaj.pocketnix.core.GuestRecord
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [ClipboardFeature] keeps the guest's clipboard and Android's in step while attached. */
class ClipboardFeatureTest {
    private val harness = FeatureHarness()
    private val agents = mutableListOf<FakeAgent>()
    private val requests = LinkedBlockingQueue<JSONObject>()
    private val controls = LinkedBlockingQueue<FakeConn>()

    private val guests = Guests()

    /** [ClipboardFeature] over [phone], for the active one of [guests]. */
    private fun feature(phone: PhoneClipboard = Clipboard()) = ClipboardFeature(phone, "test", guests)

    /** The app's guests: the phone's own is active until [activate]. */
    private class Guests : ClipboardGuests {
        /** What each guest's preferences hold, by its id and the key. */
        val stored = ConcurrentHashMap<Pair<String, String>, String>()

        @Volatile override var saved: GuestRecord = PHONE

        @Volatile override var connected: GuestRecord = PHONE

        @Volatile override var engine: EngineCapabilities = ON_PHONE

        override fun read(guest: GuestRecord, key: String) = stored[guest.id to key]

        override fun write(guest: GuestRecord, key: String, value: String) {
            stored[guest.id to key] = value
        }

        override fun remove(guest: GuestRecord, key: String) {
            stored.remove(guest.id to key)
        }

        fun activate(guest: GuestRecord) {
            saved = guest
            connected = guest
            engine = if (guest is GuestRecord.Local) ON_PHONE else EngineCapabilities.REMOTE
        }

        /** [DESK] has the user's consent from an earlier run. */
        fun grantDesk() {
            stored[DESK.id to SYNC] = DESK_GRANT
        }
    }

    /** The switch turned for [guest], as the settings dialog or a scripted knob does. */
    private fun consent(feature: ClipboardFeature, granted: Boolean, guest: GuestRecord = guests.saved) = feature.optIn.storage!!.write(guest, granted)

    /** Whether a focus has [feature] read Android's clipboard, which it finds empty. */
    private fun readsOnFocus(feature: ClipboardFeature): Boolean {
        var read = false
        feature.focused {
            read = true
            null
        }
        return read
    }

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

        override fun seen(clip: ClipData): ClipSnapshot? = snapshot.also { forgotten = false }

        @Volatile private var forgotten = false

        override fun forget() {
            forgotten = true
        }

        override fun putText(label: String, text: String, sensitive: Boolean) = log.put("text $text sensitive=$sensitive")

        override fun putData(label: String, mime: String, sensitive: Boolean, fill: (OutputStream) -> Unit) {
            val out = ByteArrayOutputStream()
            fill(out)
            log.put("data $mime ${out.toByteArray().decodeToString()}")
        }

        override fun <T> withData(mime: String, onPhone: Boolean, send: (size: Long, input: InputStream) -> T): T {
            if (forgotten) throw IOException("it was forgotten")
            val bytes = pasted?.toByteArray() ?: throw IOException("nothing to paste")
            return send(bytes.size.toLong(), bytes.inputStream())
        }

        fun next(): String? = log.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS)
    }

    /**
     * An agent whose control stream sends [pushes], then answers every
     * request; its save and share streams go to [streams].
     */
    private fun agent(
        pushes: List<JSONObject>,
        answer: (JSONObject) -> Map<String, Any> = { emptyMap() },
        features: Map<String, Int>? = SERVING,
        streams: (FakeConn) -> Unit = {}
    ) = FakeAgent(features = features, answer = answer) { c ->
        when (c.hello.optString("stream")) {
            Wire.STREAM_CONTROL -> {
                controls.put(c)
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

    /**
     * Listed after the clipboard: the host attaches in list order and detaches
     * in reverse, on one thread, so what [FeatureHarness.awaitTrue] reads here
     * tells the clipboard's state too. A link up doesn't: [FeatureHarness.onHost]
     * can run before the host has acted on it.
     */
    private class Marker : Feature {
        override val id = "marker"

        var attached = false
        var stopped = false

        override fun attach(host: FeatureHost, scope: CoroutineScope) {
            attached = true
            stopped = false
        }

        override fun detach(closeWindows: Boolean) {
            attached = false
            stopped = closeWindows
        }
    }

    /** A guest whose agent answers only while [up], as one that's booting or restarting does. */
    private inner class Guest(features: Map<String, Int>? = SERVING, pushes: List<JSONObject> = emptyList(), streams: (FakeConn) -> Unit = {}) {
        @Volatile var up = true
        private val agent = agent(pushes, features = features, streams = streams)
        val dialer = AgentDialer { if (up) agent.dialer.dial() else throw IOException("the agent isn't listening") }

        /** Drops the link and keeps it down; the feature has detached on return. */
        fun drop(marker: Marker) {
            up = false
            controls.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS)!!.input.close()
            harness.awaitTrue("the drop's detach") { !marker.attached }
        }
    }

    private fun nextRequest(): JSONObject? = requests.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS)

    @Test
    fun aGuestCopyReachesTheClipboardAndIsNotHandedBack() {
        val clipboard = Clipboard()
        val feature = feature(clipboard)
        harness.start(agent(listOf(JSONObject().put("type", Wire.TYPE_GUEST_CLIPBOARD).put("text", "hello").put("sensitive", true))).dialer, listOf(feature), capabilities = ON_PHONE)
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
        val feature = feature(clipboard)
        val marker = Marker()
        harness.start(agent(emptyList()).dialer, listOf(feature, marker), capabilities = ON_PHONE)
        harness.awaitTrue("the feature's attach") { marker.attached }

        feature.focused { clip }
        clipboard.snapshot = ClipSnapshot("from android", listOf("text/plain"), 1)
        feature.focused { clip }
        assertEquals("from android", nextRequest()!!.getString("text"))
        assertNull(requests.poll())
    }

    /** A clip seen with no guest running would otherwise go to the next one started. */
    @Test
    fun aKeptClipIsNotTheNextGuests() {
        val clipboard = Clipboard()
        val feature = feature(clipboard)
        val marker = Marker()
        clipboard.snapshot = ClipSnapshot("from android", listOf("text/plain"), 1)
        feature.focused { ClipData(null, arrayOf("text/plain"), ClipData.Item("from android")) }
        feature.guestChanged(GuestRecord.Remote("desk", "Desk", GuestRecord.Transport.TCP, "h", 1, "", "", null))

        harness.start(agent(emptyList()).dialer, listOf(feature, marker), capabilities = ON_PHONE)
        harness.awaitTrue("the feature's attach") { marker.attached }
        assertNull(requests.poll(1, TimeUnit.SECONDS))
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
        harness.start(agent.dialer, listOf(feature(clipboard)), capabilities = ON_PHONE)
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
        harness.start(agent.dialer, listOf(feature(Clipboard(pasted = "from android"))), capabilities = ON_PHONE)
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
        val marker = Marker()
        harness.start(agent.dialer, listOf(feature(clipboard), marker), capabilities = ON_PHONE)
        assertTrue("the copy's stream opened", started.await(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS))

        // The link goes first, as when the agent exits first in a graceful stop.
        harness.control.stop()
        harness.awaitTrue("the drop's detach") { !marker.attached }
        harness.running.value = false
        assertTrue("the copy's stream ended", ended.await(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS))
        assertTrue("nothing reached the clipboard", clipboard.log.isEmpty())
    }

    private fun text(s: String, at: Long = 1, sensitive: Boolean = false) = ClipSnapshot(s, listOf("text/plain"), at, sensitive)

    private fun sentText(): String? = nextRequest()?.takeIf { it.getString("type") == Wire.TYPE_SET_CLIPBOARD }?.getString("text")

    /** Attaches [feature] to [guest] and waits until it has. */
    private fun attach(feature: ClipboardFeature, guest: Guest, marker: Marker = Marker(), capabilities: EngineCapabilities = ON_PHONE): Marker {
        guests.activate(if (capabilities.localDisk) PHONE else DESK)
        harness.start(guest.dialer, listOf(feature, marker), capabilities = capabilities)
        harness.awaitTrue("the feature's attach") { marker.attached }
        return marker
    }

    @Test
    fun aClipSeenBeforeTheAgentIsUpIsOfferedOnAttach() {
        val feature = feature()
        feature.offer(text("seen early"))
        attach(feature, Guest())
        assertEquals("seen early", sentText())
    }

    @Test
    fun aKeptClipIsOfferedOnce() {
        val feature = feature()
        feature.offer(text("seen early"))
        attach(feature, Guest())
        assertEquals("seen early", sentText())

        // Focus reads the same clip again, and the next clip shows nothing came before it.
        feature.offer(text("seen early"))
        feature.offer(text("newer", at = 2))
        assertEquals("newer", sentText())
    }

    @Test
    fun aKeptClipIsNotOfferedAgainOnTheNextAttach() {
        val guest = Guest()
        val feature = feature()
        feature.offer(text("seen early"))
        val marker = attach(feature, guest)
        assertEquals("seen early", sentText())
        // The guest moves on, so only a kept clip could bring the first one back.
        feature.offer(text("newer", at = 2))
        assertEquals("newer", sentText())

        guest.drop(marker)
        guest.up = true
        harness.awaitTrue("the next attach") { marker.attached }
        feature.offer(text("after", at = 3))
        assertEquals("after", sentText())
    }

    @Test
    fun aFocusWhileTheKeptClipIsOnItsWayDoesNotSendItAgain() {
        val answer = CountDownLatch(1)
        val a = FakeAgent(features = SERVING) { c ->
            while (true) {
                val req = c.readJson() ?: break
                if (req.optString("type") == Wire.TYPE_PING) continue
                requests.put(req)
                answer.await(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS)
                c.send(JSONObject().put("type", req.optString("type")).put("id", req.getInt("id")))
            }
        }.also { agents += it }
        val feature = feature()
        feature.offer(text("seen early"))
        harness.start(a.dialer, listOf(feature), capabilities = ON_PHONE)
        // Unanswered until [answer]: the clip is on its way.
        assertEquals("seen early", sentText())

        feature.offer(text("seen early"))
        answer.countDown()
        feature.offer(text("newer", at = 2))
        assertEquals("newer", sentText())
    }

    @Test
    fun aNewerClipReplacesTheKeptOne() {
        val feature = feature()
        feature.offer(text("older"))
        feature.offer(text("newer", at = 2))
        attach(feature, Guest())
        assertEquals("newer", sentText())
    }

    @Test
    fun aSensitiveClipIsNotKeptAndEndsTheOneBefore() {
        val feature = feature()
        feature.offer(text("older"))
        feature.offer(text("hunter2", at = 2, sensitive = true))
        attach(feature, Guest())

        feature.offer(text("after", at = 3))
        assertEquals("after", sentText())
    }

    @Test
    fun aSensitiveClipStillGoesToAnAttachedGuest() {
        val feature = feature()
        attach(feature, Guest())
        feature.offer(text("hunter2", sensitive = true))
        val sent = nextRequest()!!
        assertEquals("hunter2", sent.getString("text"))
        assertTrue(sent.getBoolean("sensitive"))
    }

    @Test
    fun aGuestCopyComingBackEndsTheKeptClip() {
        val clip = ClipData(null, arrayOf("text/plain"), ClipData.Item("ignored"))
        val clipboard = Clipboard()
        val feature = feature(clipboard)
        feature.offer(text("older"))
        // [Clipboard.snapshot] null: what [PhoneClipboard.seen] says of a guest's own copy.
        feature.focused { clip }
        attach(feature, Guest())

        feature.offer(text("after", at = 2))
        assertEquals("after", sentText())
    }

    @Test
    fun aKeptClipThatIsAGuestsCopyIsNotHandedBack() {
        val guest = Guest(pushes = listOf(JSONObject().put("type", Wire.TYPE_GUEST_CLIPBOARD).put("text", "from guest")))
        val clipboard = Clipboard()
        val feature = feature(clipboard)
        val marker = attach(feature, guest)
        assertEquals("text from guest sensitive=false", clipboard.next())
        // The push's handler has finished once the host's thread is past it.
        harness.onHost {}
        guest.drop(marker)

        feature.offer(text("from guest"))
        guest.up = true
        harness.awaitTrue("the next attach") { marker.attached }
        feature.offer(text("after", at = 2))
        assertEquals("after", sentText())
    }

    @Test
    fun aKeptClipSurvivesALinkDrop() {
        val guest = Guest()
        val feature = feature()
        val marker = attach(feature, guest)
        guest.drop(marker)

        feature.offer(text("seen while down"))
        // The host may detach a detached feature again.
        harness.onHost { feature.detach(closeWindows = false) }
        guest.up = true
        assertEquals("seen while down", sentText())
    }

    @Test
    fun aGuestStopForgetsTheKeptClip() {
        val guest = Guest()
        val feature = feature()
        val marker = attach(feature, guest)
        guest.drop(marker)
        feature.offer(text("the old guest's"))

        harness.running.value = false
        harness.awaitTrue("the stop's detach") { marker.stopped }
        guest.up = true
        harness.running.value = true
        harness.awaitTrue("the next guest's attach") { marker.attached }
        feature.offer(text("after", at = 2))
        assertEquals("after", sentText())
    }

    @Test
    fun aClipSeenWhileTheGuestIsStoppedIsOfferedOnItsNextStart() {
        val guest = Guest()
        val feature = feature()
        val marker = attach(feature, guest)
        harness.running.value = false
        harness.awaitTrue("the stop's detach") { marker.stopped }

        feature.offer(text("seen while stopped"))
        harness.running.value = true
        assertEquals("seen while stopped", sentText())
    }

    @Test
    fun anAgentWithoutTheClipboardFeatureGetsNoClip() {
        val feature = feature()
        feature.offer(text("kept"))
        attach(feature, Guest(features = Protocol.FEATURES - Wire.FEATURE_CLIPBOARD))
        feature.offer(text("attached", at = 2))

        // Nothing the attach or the offer sent came before it.
        settle()
    }

    @Test
    fun aLegacyAgentGetsTheKeptClip() {
        val feature = feature()
        feature.offer(text("kept"))
        attach(feature, Guest(features = null))
        assertEquals("kept", sentText())
    }

    /** Returns once the sends before it are answered and recorded: calls take turns, and a send records its answer on the host's thread. */
    private fun settle() {
        harness.onHost { harness.control.call(JSONObject().put("type", "after")) }
        assertEquals("after", nextRequest()!!.getString("type"))
    }

    /** The stop of a guest, and the start of the next: the clipboard has attached again on return. */
    private fun restart(marker: Marker) {
        harness.running.value = false
        harness.awaitTrue("the stop's detach") { marker.stopped }
        harness.running.value = true
        harness.awaitTrue("the next attach") { marker.attached }
    }

    /** A drop and the link coming back, as an agent's restart looks: the clipboard has attached again on return. */
    private fun reconnect(guest: Guest, marker: Marker) {
        guest.drop(marker)
        guest.up = true
        harness.awaitTrue("the next attach") { marker.attached }
    }

    @Test
    fun aClipTheOldGuestHadReachesTheNextOne() {
        val feature = feature()
        val marker = attach(feature, Guest())
        feature.offer(text("a"))
        assertEquals("a", sentText())
        settle()

        restart(marker)
        feature.offer(text("a"))
        assertEquals("a", sentText())
    }

    @Test
    fun aClipTheAgentHadReachesItAfterARestart() {
        val guest = Guest()
        val feature = feature()
        val marker = attach(feature, guest)
        feature.offer(text("a"))
        assertEquals("a", sentText())
        settle()

        reconnect(guest, marker)
        feature.offer(text("a"))
        assertEquals("a", sentText())
    }

    @Test
    fun aKeptClipTheAgentHadReachesItAfterARestart() {
        val guest = Guest()
        val feature = feature()
        val marker = attach(feature, guest)
        feature.offer(text("a"))
        assertEquals("a", sentText())
        settle()

        guest.drop(marker)
        feature.offer(text("a"))
        guest.up = true
        assertEquals("a", sentText())
    }

    @Test
    fun aGuestsCopyIsNotHandedBackToTheNextGuest() {
        val guest = Guest(pushes = listOf(JSONObject().put("type", Wire.TYPE_GUEST_CLIPBOARD).put("text", "from guest")))
        val clipboard = Clipboard()
        val feature = feature(clipboard)
        val marker = attach(feature, guest)
        assertEquals("text from guest sensitive=false", clipboard.next())
        // The push's handler has finished once the host's thread is past it.
        harness.onHost {}

        restart(marker)
        feature.offer(text("from guest"))
        feature.offer(text("after", at = 2))
        assertEquals("after", sentText())
    }

    /** A guest whose share streams, a typed paste's answers, land in [shared]. */
    private fun pastingGuest(shared: LinkedBlockingQueue<String>) = Guest(streams = { c ->
        if (c.hello.optString("stream") == Wire.STREAM_SHARE) {
            val bytes = c.input.readNBytes(c.hello.getInt("size"))
            c.send(JSONObject().put("type", Wire.TYPE_DONE))
            shared.put(bytes.decodeToString())
        }
    })

    /** Asks for the clipboard's data on the newest control stream, as the agent does for a guest's typed paste of a type it still lists. */
    private fun guestPastes() {
        // The clipboard may attach before the agent's thread has put its stream here.
        val first = controls.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS)!!
        generateSequence(first) { controls.poll() }.last().send(JSONObject().put("type", Wire.TYPE_CLIPBOARD_REQUEST).put("ref", "p1").put("mime", "text/*"))
    }

    private fun assertPasteRefused(shared: LinkedBlockingQueue<String>) {
        val done = nextRequest()
        assertNotNull("no refusal, and the guest got: ${shared.toList()}", done)
        assertEquals(Wire.TYPE_GUEST_DONE, done!!.getString("type"))
        assertEquals("p1", done.getString("ref"))
        assertTrue("says why", done.getString("error").isNotEmpty())
        assertTrue("nothing was shared", shared.isEmpty())
    }

    @Test
    fun aSensitiveClipSeenWhileDetachedAnswersNoPaste() {
        val shared = LinkedBlockingQueue<String>()
        val guest = pastingGuest(shared)
        val feature = feature(Clipboard(pasted = "hunter2"))
        val marker = attach(feature, guest)

        guest.drop(marker)
        feature.offer(text("hunter2", sensitive = true))
        guest.up = true
        harness.awaitTrue("the next attach") { marker.attached }
        guestPastes()
        assertPasteRefused(shared)
    }

    @Test
    fun aSensitiveClipSeenWhileDetachedAnswersNoPasteFromTheNextGuest() {
        val shared = LinkedBlockingQueue<String>()
        val guest = pastingGuest(shared)
        val feature = feature(Clipboard(pasted = "hunter2"))
        val marker = attach(feature, guest)
        guest.drop(marker)
        feature.offer(text("hunter2", sensitive = true))
        guest.up = true
        harness.awaitTrue("the next attach") { marker.attached }

        restart(marker)
        guestPastes()
        assertPasteRefused(shared)
    }

    @Test
    fun aSensitiveClipOfferedWhileAttachedAnswersItsPaste() {
        val shared = LinkedBlockingQueue<String>()
        val feature = feature(Clipboard(pasted = "hunter2"))
        attach(feature, pastingGuest(shared))

        feature.offer(text("hunter2", sensitive = true))
        assertTrue(nextRequest()!!.getBoolean("sensitive"))
        guestPastes()
        assertEquals("hunter2", shared.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS))
    }

    @Test
    fun aSensitiveClipAnswersItsPasteOnceAFocusOffersIt() {
        val shared = LinkedBlockingQueue<String>()
        val guest = pastingGuest(shared)
        val feature = feature(Clipboard(pasted = "hunter2"))
        val marker = attach(feature, guest)
        guest.drop(marker)
        feature.offer(text("hunter2", sensitive = true))
        guest.up = true
        harness.awaitTrue("the next attach") { marker.attached }

        feature.offer(text("hunter2", sensitive = true))
        assertTrue(nextRequest()!!.getBoolean("sensitive"))
        guestPastes()
        assertEquals("hunter2", shared.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS))
    }

    @Test
    fun aNewerClipSeenWhileDetachedAnswersThePaste() {
        val shared = LinkedBlockingQueue<String>()
        val guest = pastingGuest(shared)
        val feature = feature(Clipboard(pasted = "newer"))
        val marker = attach(feature, guest)
        guest.drop(marker)
        feature.offer(text("hunter2", sensitive = true))
        feature.offer(text("newer", at = 2))
        guest.up = true
        assertEquals("newer", sentText())

        guestPastes()
        assertEquals("newer", shared.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS))
    }

    /**
     * A focus keeping its clip before the feature hears of it, as `AndroidClipboard` does: a paste
     * in that gap passes the feature's own check, and must be refused by the clip it reads.
     */
    private class ClipboardInAGap(private val snapshot: ClipSnapshot, private val onPaste: String) : PhoneClipboard {
        val inTheGap = CountDownLatch(1)
        val goOn = CountDownLatch(1)
        private val last = SeenClipboard<String>()

        override fun seen(clip: ClipData): ClipSnapshot {
            last.keep(onPaste, snapshot.sensitive)
            inTheGap.countDown()
            goOn.await()
            return snapshot
        }

        override fun forget() = last.forget()
        override fun putText(label: String, text: String, sensitive: Boolean) = Unit
        override fun putData(label: String, mime: String, sensitive: Boolean, fill: (OutputStream) -> Unit) = Unit

        override fun <T> withData(mime: String, onPhone: Boolean, send: (size: Long, input: InputStream) -> T): T {
            val bytes = last.forPaste(onPhone).toByteArray()
            return send(bytes.size.toLong(), bytes.inputStream())
        }
    }

    private fun aPasteInTheGap(capabilities: EngineCapabilities, shared: LinkedBlockingQueue<String>) {
        if (!capabilities.localDisk) guests.grantDesk()
        val clipboard = ClipboardInAGap(text("hunter2", sensitive = true), "hunter2")
        val feature = feature(clipboard)
        attach(feature, pastingGuest(shared), capabilities = capabilities)
        val focus = thread { feature.focused { ClipData(null, arrayOf("text/plain"), ClipData.Item("ignored")) } }
        assertTrue(clipboard.inTheGap.await(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS))
        guestPastes()
        gapDone = {
            clipboard.goOn.countDown()
            focus.join()
        }
    }

    private var gapDone: () -> Unit = {}

    @Test
    fun aPasteBetweenAFocusAndItsOfferIsRefusedOffThePhone() {
        val shared = LinkedBlockingQueue<String>()
        aPasteInTheGap(EngineCapabilities.REMOTE, shared)
        assertPasteRefused(shared)
        gapDone()
    }

    @Test
    fun aPasteInThatGapIsAnsweredOnThePhonesOwnGuest() {
        val shared = LinkedBlockingQueue<String>()
        aPasteInTheGap(ON_PHONE, shared)
        assertEquals("hunter2", shared.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS))
        gapDone()
    }

    /** Off the phone it doesn't cross by itself: no text, no types. The next plain clip is the next thing the agent hears. */
    @Test
    fun aSensitiveClipStaysOffAGuestOffThePhone() {
        guests.grantDesk()
        val feature = feature()
        attach(feature, Guest(), capabilities = EngineCapabilities.REMOTE)
        feature.offer(text("hunter2", sensitive = true))
        feature.offer(ClipSnapshot("", listOf("application/x-key"), 2, sensitive = true))
        feature.offer(text("plain", at = 3))
        assertEquals("plain", sentText())
    }

    @Test
    fun aPasteOffThePhoneIsRefusedForASensitiveClip() {
        guests.grantDesk()
        val shared = LinkedBlockingQueue<String>()
        val feature = feature(Clipboard(pasted = "hunter2"))
        attach(feature, pastingGuest(shared), capabilities = EngineCapabilities.REMOTE)
        feature.offer(text("hunter2", sensitive = true))
        guestPastes()
        assertPasteRefused(shared)
    }

    @Test
    fun aPlainClipStillCrossesOffThePhoneAndAnswersItsPaste() {
        guests.grantDesk()
        val shared = LinkedBlockingQueue<String>()
        val feature = feature(Clipboard(pasted = "plain"))
        attach(feature, pastingGuest(shared), capabilities = EngineCapabilities.REMOTE)
        feature.offer(text("plain"))
        assertEquals("plain", sentText())
        guestPastes()
        assertEquals("plain", shared.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS))
    }

    /** Android says the app looked at the clipboard: a machine that doesn't take the clip isn't worth that. */
    @Test
    fun aFocusReadsTheClipboardOnlyForAGuestThatTakesIt() {
        val feature = feature()
        assertTrue("the phone's own guest, which needs no grant", readsOnFocus(feature))

        guests.activate(DESK)
        assertFalse("a machine off the phone, not opted in", readsOnFocus(feature))
        consent(feature, granted = true)
        assertTrue("a machine off the phone, opted in", readsOnFocus(feature))
        consent(feature, granted = false)
        assertFalse("taken back", readsOnFocus(feature))
    }

    /** What the engine can do says where the guest is, not the record's kind. */
    @Test
    fun theEnginesDiskSaysTheGuestIsOnThePhone() {
        guests.engine = EngineCapabilities.REMOTE
        assertFalse(readsOnFocus(feature()))
    }

    /** A grant is compared as it was stored: one a user gave an earlier version has to stay the string this one makes. */
    @Test
    fun aStoredGrantStaysValid() {
        val feature = feature()
        guests.activate(DESK)
        guests.grantDesk()
        assertTrue(readsOnFocus(feature))

        guests.stored.clear()
        consent(feature, granted = true)
        assertEquals(mapOf((DESK.id to SYNC) to DESK_GRANT), guests.stored.toMap())
    }

    @Test
    fun aGrantIsTheMachinesOwn() {
        val feature = feature()
        guests.activate(DESK)
        consent(feature, granted = true)
        guests.activate(LAB)
        assertFalse(readsOnFocus(feature))
        guests.activate(DESK)
        assertTrue(readsOnFocus(feature))
    }

    /** An edit or a new pin of the saved record takes the grant at once, though the app still talks to the old machine. */
    @Test
    fun aGrantEndsWithWhatItNames() {
        val feature = feature()
        guests.activate(DESK)
        guests.grantDesk()
        val others = mapOf(
            "another host" to DESK.copy(host = "elsewhere.lan"),
            "another port" to DESK.copy(port = 2222),
            "another user" to DESK.copy(user = "someone"),
            "another socket" to DESK.copy(socketPath = "/run/user/1000/other.sock"),
            "another transport" to DESK.copy(transport = GuestRecord.Transport.TCP),
            "a new pin" to DESK.copy(hostKey = "SHA256:other"),
            "no pin" to DESK.copy(hostKey = null)
        )
        for ((what, other) in others) {
            guests.saved = other
            guests.connected = DESK
            assertFalse("$what saved", readsOnFocus(feature))
            guests.saved = DESK
            guests.connected = other
            assertFalse("$what connected", readsOnFocus(feature))
            guests.saved = other
            assertFalse("$what on both", readsOnFocus(feature))
        }
        guests.activate(DESK.copy(name = "Workstation"))
        assertTrue("a rename", readsOnFocus(feature))
    }

    /** Given after an edit, a grant is the new machine's: the one still connected doesn't get it. */
    @Test
    fun aGrantGivenAfterAnEditWaitsForItsConnection() {
        val feature = feature()
        val elsewhere = DESK.copy(host = "elsewhere.lan")
        guests.activate(DESK)
        guests.saved = elsewhere
        consent(feature, granted = true)
        assertFalse("the machine it is still connected to", readsOnFocus(feature))
        guests.connected = elsewhere
        assertTrue("the connection the edit makes", readsOnFocus(feature))
    }

    /** Two records whose text runs together are still two machines. */
    @Test
    fun aGrantKeepsTheMachinesFieldsApart() {
        val feature = feature()
        val any = DESK.copy(host = "a@b", user = "c")
        guests.activate(any)
        consent(feature, granted = true)
        assertTrue("the same machine", readsOnFocus(feature))
        guests.activate(any.copy(host = "b", user = "a@c"))
        assertFalse("a record whose text runs the other way", readsOnFocus(feature))
    }

    @Test
    fun anEditedMachineGetsNoClipAndNoPaste() {
        for (edited in listOf(DESK.copy(host = "elsewhere.lan"), DESK.copy(hostKey = "SHA256:other"))) {
            val feature = feature()
            guests.activate(DESK)
            guests.grantDesk()
            feature.offer(text("plain"))
            guests.saved = edited
            assertFalse(readsOnFocus(feature))
        }
        val shared = LinkedBlockingQueue<String>()
        val feature = feature(Clipboard(pasted = "plain"))
        guests.grantDesk()
        attach(feature, pastingGuest(shared), capabilities = EngineCapabilities.REMOTE)
        feature.offer(text("plain"))
        assertEquals("plain", sentText())

        guests.saved = DESK.copy(host = "elsewhere.lan")
        feature.offer(text("newer", at = 2))
        settle()
        guestPastes()
        assertPasteRefused(shared)
    }

    /** The host's thread is held while the paste arrives, so the consent goes before the paste is taken up. */
    @Test
    fun aConsentTakenBackWhileAPasteWaitsRefusesIt() {
        val shared = LinkedBlockingQueue<String>()
        val feature = feature(Clipboard(pasted = "plain"))
        guests.grantDesk()
        attach(feature, pastingGuest(shared), capabilities = EngineCapabilities.REMOTE)
        harness.onHost {
            guestPastes()
            consent(feature, granted = false)
        }
        assertPasteRefused(shared)
    }

    @Test
    fun aConsentTakenBackBeforeAClipLeavesSendsNothing() {
        val feature = feature()
        guests.grantDesk()
        attach(feature, Guest(), capabilities = EngineCapabilities.REMOTE)
        // The send is launched on the host's thread, which this holds.
        harness.onHost {
            feature.offer(text("plain"))
            consent(feature, granted = false)
        }
        settle()
    }

    /** Either way the switch goes, and when it stores nothing new, what was kept for the machine ends. */
    @Test
    fun anyWriteOfTheConsentForgetsTheKeptClip() {
        for (granted in listOf(true, false)) {
            val feature = feature()
            guests.activate(DESK)
            guests.grantDesk()
            feature.offer(text("kept"))
            consent(feature, granted)
            guests.grantDesk()
            val marker = attach(feature, Guest(), capabilities = EngineCapabilities.REMOTE)
            settle()
            harness.control.stop()
            harness.awaitTrue("the drop's detach") { !marker.attached }
        }
    }

    /** A guest on the phone has nothing to consent to: a write stores nothing and forgets nothing. */
    @Test
    fun aWriteForAGuestOnThePhoneDoesNothing() {
        val feature = feature()
        feature.offer(text("kept"))
        consent(feature, granted = false)
        consent(feature, granted = true)
        assertTrue(guests.stored.isEmpty())
        attach(feature, Guest())
        assertEquals("kept", sentText())
    }

    /** Both opted in, and still neither hears what was seen for the other. */
    @Test
    fun aSwitchBetweenMachinesTakesNothingOfTheOldClip() {
        val shared = LinkedBlockingQueue<String>()
        val feature = feature(Clipboard(pasted = "the desk's"))
        for (machine in listOf(LAB, DESK)) {
            guests.activate(machine)
            consent(feature, granted = true)
        }
        feature.offer(text("the desk's"))
        guests.activate(LAB)
        feature.guestChanged(LAB)

        val marker = Marker()
        harness.start(pastingGuest(shared).dialer, listOf(feature, marker), capabilities = EngineCapabilities.REMOTE)
        harness.awaitTrue("the feature's attach") { marker.attached }
        settle()
        guestPastes()
        assertPasteRefused(shared)
    }

    /** A machine off the phone takes no clip until the user opts it in, and until then its pastes get nothing. */
    @Test
    fun aMachineOffThePhoneHasNoClipUntilItIsOptedIn() {
        val shared = LinkedBlockingQueue<String>()
        val feature = feature(Clipboard(pasted = "plain"))
        attach(feature, pastingGuest(shared), capabilities = EngineCapabilities.REMOTE)

        feature.offer(text("plain"))
        settle()
        guestPastes()
        assertPasteRefused(shared)
    }

    /** A clip seen while off isn't kept for the machine either: a consent given later isn't one for it. */
    @Test
    fun aClipSeenWhileOffIsNotKeptForLater() {
        val feature = feature()
        guests.activate(DESK)
        feature.offer(text("seen while off"))
        guests.grantDesk()
        attach(feature, Guest(), capabilities = EngineCapabilities.REMOTE)

        // Nothing kept was sent on the attach: the next request is the one after it.
        settle()
    }

    /**
     * Writing the consent forgets the clip the app kept and what it had waiting, so giving it
     * again before a new focus answers a paste with nothing: the machine starts over from a focus.
     */
    @Test
    fun aConsentTakenBackAndGivenAgainAnswersNoPaste() {
        val shared = LinkedBlockingQueue<String>()
        val feature = feature(Clipboard(pasted = "hunter2"))
        guests.grantDesk()
        attach(feature, pastingGuest(shared), capabilities = EngineCapabilities.REMOTE)
        feature.offer(text("hunter2"))
        assertEquals("hunter2", sentText())

        // Off and on again with no focus between, as the switch or a scripted knob does.
        consent(feature, granted = false)
        consent(feature, granted = true)
        guestPastes()
        assertPasteRefused(shared)
    }

    /** Opting in reaches the next focus: a clip the app saw while off, and kept to itself, goes then. */
    @Test
    fun optingInSendsTheClipFromTheNextFocus() {
        val feature = feature()
        attach(feature, Guest(), capabilities = EngineCapabilities.REMOTE)
        feature.offer(text("plain"))
        settle()

        consent(feature, granted = true)
        feature.offer(text("plain"))
        assertEquals("plain", sentText())
    }

    /** What was seen for one guest answers no other, sensitive or not, with no focus in between. */
    @Test
    fun aSwitchForgetsWhatWasSeen() {
        val shared = LinkedBlockingQueue<String>()
        val feature = feature(Clipboard(pasted = "plain"))
        attach(feature, pastingGuest(shared))
        feature.offer(text("plain"))
        assertEquals("plain", sentText())
        feature.guestChanged(GuestRecord.Local("Phone", "avf"))
        guestPastes()
        assertPasteRefused(shared)
    }

    /** A password manager's clear must clear this copy too, on a phone's guest as on a remote. */
    @Test
    fun aClipboardFoundEmptyIsForgotten() {
        val shared = LinkedBlockingQueue<String>()
        val feature = feature(Clipboard(pasted = "hunter2"))
        attach(feature, pastingGuest(shared))
        feature.offer(text("hunter2", sensitive = true))
        assertTrue(nextRequest()!!.getBoolean("sensitive"))
        feature.focused { null }
        guestPastes()
        assertPasteRefused(shared)
    }

    private companion object {
        // A guest on this phone: the same device, so a sensitive clip keeps its mark and crosses.
        val ON_PHONE = EngineCapabilities.REMOTE.copy(power = true, localDisk = true)
        val SERVING = Protocol.FEATURES + (Wire.FEATURE_CLIPBOARD to Wire.FEATURE_CLIPBOARD_VERSION)

        val PHONE = GuestRecord.Local("Phone", "avf")
        val DESK = GuestRecord.Remote("desk", "Desk", GuestRecord.Transport.SSH, "desk.lan", 22, "nick", "", "SHA256:desk")
        val LAB = GuestRecord.Remote("lab", "Lab", GuestRecord.Transport.SSH, "lab.lan", 22, "nick", "", "SHA256:lab")

        const val SYNC = "clipboard.sync"

        /** [DESK]'s grant as stored. */
        const val DESK_GRANT = """{"port":22,"host":"desk.lan","transport":"SSH","socket":"","user":"nick","key":"SHA256:desk"}"""
    }
}
