package dev.nickolaj.pocketnix.notify

import dev.nickolaj.pocketnix.agent.FakeAgent
import dev.nickolaj.pocketnix.agent.FakeConn
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.FeatureHarness
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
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

        /** What Android shows of each guest's questions. */
        val shade = ConcurrentHashMap<String, Set<Long>>()

        @Volatile var showing = true

        override fun post(guest: String, n: GuestNotification, ask: Boolean): Boolean {
            log.put("${if (ask) "ask" else "post"} $guest ${n.id} ${n.title} ${n.buttons}")
            return showing
        }
        override fun cancel(guest: String, id: Long) = log.put("cancel $guest $id")
        override fun asks(guest: String): Set<Long> = shade[guest].orEmpty()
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

    /** An agent whose control streams take what the test sends, and refuse the answers while [refusing]. */
    private inner class Asker : Closeable {
        private val conns = LinkedBlockingQueue<FakeConn>()

        @Volatile var refusing = false
        private val agent = FakeAgent { c ->
            if (c.hello.optString("stream") != Wire.STREAM_CONTROL) return@FakeAgent
            conns.put(c)
            while (true) {
                val req = c.readJson() ?: break
                val type = req.optString("type")
                if (refusing && type != Wire.TYPE_PING) c.sendError("no", Wire.CODE_INVALID, req.getInt("id")) else c.send(JSONObject().put("type", type).put("id", req.getInt("id")))
                // Last, so what a test sends once it has the request follows its answer.
                if (type != Wire.TYPE_PING) requests.put(req)
            }
        }
        val dialer get() = agent.dialer

        fun connected(): FakeConn = conns.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS)!!
        override fun close() = agent.close()
    }

    private fun FakeConn.push(vararg ids: Long) = send(
        JSONObject().put("type", Wire.TYPE_ASKS).put("asks", JSONArray(ids.map { JSONObject().put("type", Wire.TYPE_NOTIFY).put("notification", it).put("title", "Q") }))
    )

    @Test
    fun aQuestionIsPostedOnceAndWithdrawnWhenItLeavesTheList() = Asker().use { asker ->
        val notices = Notices()
        harness.start(asker.dialer, listOf(NotifyFeature(notices)))
        val c = asker.connected()
        c.push(1)
        c.push(1, 2)
        c.push(2)
        assertEquals(listOf("ask local 1 Q []", "ask local 2 Q []", "cancel local 1"), List(3) { notices.next() })
    }

    @Test
    fun aQuestionLeftInTheShadeIsWithdrawnOnConnect() = Asker().use { asker ->
        val notices = Notices()
        notices.shade["local"] = setOf(1, 2)
        notices.shade["desk"] = setOf(3)
        harness.start(asker.dialer, listOf(NotifyFeature(notices)))
        asker.connected().push(2, 4)
        assertEquals("only the one that ended, and the one still open isn't posted again", listOf("cancel local 1", "ask local 4 Q []"), List(2) { notices.next() })
    }

    @Test
    fun anAnsweredQuestionIsNotPostedAgainByTheNextPush() = Asker().use { asker ->
        val notices = Notices()
        val feature = NotifyFeature(notices)
        harness.start(asker.dialer, listOf(feature))
        val c = asker.connected()
        c.push(1)
        assertEquals("ask local 1 Q []", notices.next())
        harness.onHost { feature.answer("local", 1, "allow") }
        assertEquals("allow", nextRequest()!!.getString("key"))
        // Another question's push, made before the agent took the answer.
        c.push(1, 2)
        assertEquals("ask local 2 Q []", notices.next())
    }

    @Test
    fun anAnswerThatDidNotGetThroughComesBack() = Asker().use { asker ->
        val notices = Notices()
        val feature = NotifyFeature(notices)
        harness.start(asker.dialer, listOf(feature))
        val c = asker.connected()
        c.push(1)
        assertEquals("ask local 1 Q []", notices.next())
        asker.refusing = true
        harness.onHost { feature.answer("local", 1, "allow") }
        assertEquals("allow", nextRequest()!!.getString("key"))
        // A push may still overtake the refusal in the app.
        val again = generateSequence {
            c.push(1)
            notices.log.poll(50, TimeUnit.MILLISECONDS).orEmpty()
        }.take(100).firstOrNull { it.isNotEmpty() }
        assertEquals("ask local 1 Q []", again)
    }

    @Test
    fun aQuestionAndroidWontShowIsClosed() = Asker().use { asker ->
        val notices = Notices()
        notices.showing = false
        harness.start(asker.dialer, listOf(NotifyFeature(notices)))
        asker.connected().push(1)
        val closed = nextRequest()!!
        assertEquals(Wire.TYPE_NOTIFY_CLOSED, closed.getString("type"))
        assertEquals(1L, closed.getLong("notification"))
    }

    @Test
    fun stoppingTheGuestWithdrawsItsQuestionsAlsoAfterADrop() = Asker().use { asker ->
        val notices = Notices()
        val feature = NotifyFeature(notices)
        harness.start(asker.dialer, listOf(feature))
        asker.connected().push(1)
        assertEquals("ask local 1 Q []", notices.next())
        harness.onHost { feature.detach(closeWindows = false) }
        assertEquals("a drop keeps it", null, notices.log.poll())
        harness.onHost { feature.detach(closeWindows = true) }
        assertEquals("cancel local 1", notices.next())
        harness.onHost { feature.detach(closeWindows = true) }
        assertEquals("once", null, notices.log.poll())
    }
}
