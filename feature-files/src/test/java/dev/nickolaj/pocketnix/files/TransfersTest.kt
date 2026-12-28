package dev.nickolaj.pocketnix.files

import android.content.ContextWrapper
import dev.nickolaj.pocketnix.agent.FakeAgent
import dev.nickolaj.pocketnix.agent.GuestFiles
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.FeatureHarness
import dev.nickolaj.pocketnix.core.GuestRecord
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** A pick or save is answered to the guest that asked, and to no other. */
class TransfersTest {
    private val harness = FeatureHarness()
    private val requests = LinkedBlockingQueue<JSONObject>()

    private val agent = FakeAgent { c ->
        if (c.hello.optString("stream") != Wire.STREAM_CONTROL) return@FakeAgent
        while (true) {
            val req = c.readJson() ?: break
            if (req.optString("type") == Wire.TYPE_PING) continue
            requests.put(req)
            c.send(JSONObject().put("type", req.optString("type")).put("id", req.getInt("id")))
        }
    }

    @After
    fun tearDown() {
        harness.close()
        agent.close()
    }

    private val host by lazy {
        val opens = Opens(MutableStateFlow(true), NoStarter, { null }) { "" }
        val phone = object : FilesPhone {
            override fun rootsChanged() {}
            override fun retryUploads(guest: GuestRecord, files: GuestFiles) {}
        }
        val feature = FilesFeature(opens, "test", phone)
        harness.start(agent.dialer, listOf(feature)).also { harness.awaitTrue("the feature to attach") { feature.files() != null } }
    }

    private object NoStarter : Starter {
        override fun start(intent: IntentOf): Boolean = false
        override fun notice(title: String, body: String, intent: IntentOf) {}
        override fun startChosen(intent: IntentOf, what: String) {}
    }

    private fun transfersOf(guest: String): Transfers? = host.transfersOf(guest, ContextWrapper(null))

    @Test
    fun anAnswerReachesTheGuestThatAsked() {
        transfersOf(GuestRecord.LOCAL_ID)!!.cancel("r1")
        val done = requests.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS)!!
        assertEquals(Wire.TYPE_GUEST_DONE, done.getString("type"))
        assertEquals("r1", done.getString("ref"))
    }

    @Test
    fun anAnswerForAGuestThatsAwayReachesNobody() {
        assertNotNull(transfersOf(GuestRecord.LOCAL_ID))
        assertNull("the one in front isn't who asked", transfersOf("desk"))
        harness.stopGuest()
        assertNull(transfersOf(GuestRecord.LOCAL_ID))
    }
}
