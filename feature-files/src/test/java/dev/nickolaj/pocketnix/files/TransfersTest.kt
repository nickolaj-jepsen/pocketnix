package dev.nickolaj.pocketnix.files

import android.content.ContextWrapper
import dev.nickolaj.pocketnix.agent.FakeAgent
import dev.nickolaj.pocketnix.agent.GuestFiles
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.FeatureHarness
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** A pick or save of one guest, answered with another guest active, reaches neither. */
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

    private val up by lazy {
        harness.control.start(agent.dialer)
        harness.awaitUp()
    }

    private fun transfers(guest: String?, active: String = "desk"): Transfers {
        up
        return Transfers(ContextWrapper(null), harness.control, { GuestFiles(agent.dialer, "test") }, guest) { active }
    }

    @Test
    fun anAnswerForTheActiveGuestReachesIt() {
        val t = transfers("desk")
        assertTrue(t.forActiveGuest)
        t.cancel("r1")
        val done = requests.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS)!!
        assertEquals(Wire.TYPE_GUEST_DONE, done.getString("type"))
        assertEquals("r1", done.getString("ref"))
    }

    @Test
    fun anAnswerForAnotherGuestReachesNobody() {
        val t = transfers("local")
        assertFalse(t.forActiveGuest)
        assertThrows(IOException::class.java) { t.cancel("r1") }
        assertThrows(IOException::class.java) { t.picked("r1", emptyList()) }
        // Requests keep their order on the stream, so this arriving first means nothing went before it.
        transfers("desk").cancel("sentinel")
        assertEquals("sentinel", requests.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS)!!.getString("ref"))
    }
}
