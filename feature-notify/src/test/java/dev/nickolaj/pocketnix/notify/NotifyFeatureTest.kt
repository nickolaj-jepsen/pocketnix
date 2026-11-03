package dev.nickolaj.pocketnix.notify

import dev.nickolaj.pocketnix.agent.FakeAgent
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.FeatureHarness
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/** [NotifyFeature] turns the agent's notify pushes into notifications and answers them. */
class NotifyFeatureTest {
    private val harness = FeatureHarness()
    private val requests = LinkedBlockingQueue<JSONObject>()

    // Pushes the guest's notifications as go/internal/agent does, then answers every request.
    private val agent = FakeAgent { c ->
        if (c.hello.optString("stream") != Wire.STREAM_CONTROL) return@FakeAgent
        c.send(
            JSONObject().put("type", Wire.TYPE_NOTIFY).put("notification", 7).put("title", "Build").put("body", "done").put("appName", "make")
                .put("actions", JSONArray().put(JSONObject().put("key", "ok").put("label", "OK")))
        )
        c.send(JSONObject().put("type", Wire.TYPE_NOTIFY).put("title", "Old").put("body", "agent"))
        c.send(JSONObject().put("type", Wire.TYPE_NOTIFY_CLOSE).put("notification", 7))
        while (true) {
            val req = c.readJson() ?: break
            if (req.optString("type") != Wire.TYPE_PING) requests.put(req)
            if (req.has("id")) c.send(JSONObject().put("type", req.optString("type")).put("id", req.getInt("id")))
        }
    }

    @After
    fun tearDown() {
        harness.close()
        agent.close()
    }

    /** Records what it is asked to show. */
    private class Notices : GuestNotices {
        val log = LinkedBlockingQueue<String>()
        override fun post(guest: String, n: GuestNotification) = log.put("post $guest ${n.id} ${n.title} ${n.buttons}")
        override fun cancel(guest: String, id: Long) = log.put("cancel $guest $id")
        override fun notice(title: String, body: String) = log.put("notice $title $body")
        fun next(): String? = log.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS)
    }

    private fun nextRequest(): JSONObject? = requests.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS)

    @Test
    fun pushesBecomeNotificationsAndAnswersReachTheGuestWhileAttached() {
        val notices = Notices()
        val feature = NotifyFeature(notices)
        harness.start(agent.dialer, listOf(feature))
        assertEquals("post local 7 Build [(ok, OK)]", notices.next())
        assertEquals("notice Old agent", notices.next())
        assertEquals("cancel local 7", notices.next())

        feature.answer("local", 7, "ok")
        val action = nextRequest()!!
        assertEquals(Wire.TYPE_NOTIFY_ACTION, action.getString("type"))
        assertEquals(7L, action.getLong("notification"))
        assertEquals("ok", action.getString("key"))
        feature.answer("local", 7, null)
        assertEquals(Wire.TYPE_NOTIFY_CLOSED, nextRequest()!!.getString("type"))

        harness.stopGuest()
        feature.answer("local", 7, null)
        // The next request the agent sees is this one: the detached feature's answer was dropped.
        runBlocking { harness.control.call(JSONObject().put("type", "after-detach")) }
        assertEquals("after-detach", nextRequest()!!.getString("type"))
        assertEquals(1, agent.connections.get())
    }

    @Test
    fun anAnswerForAnotherGuestIsDroppedThoughItsIdIsTaken() {
        val notices = Notices()
        val feature = NotifyFeature(notices)
        harness.start(agent.dialer, listOf(feature))
        assertEquals("post local 7 Build [(ok, OK)]", notices.next())

        assertEquals("notice Old agent", notices.next())
        assertEquals("cancel local 7", notices.next())
        feature.answer("desk", 7, "ok")
        assertEquals("a chosen action says it reached nobody", true, notices.next()?.startsWith("notice "))
        feature.answer("desk", 7, null)
        assertEquals("a dismissal has nothing to say", null, notices.log.poll())
        // The next request the agent sees is this one.
        feature.answer("local", 7, "after")
        assertEquals("after", nextRequest()!!.getString("key"))
    }
}
