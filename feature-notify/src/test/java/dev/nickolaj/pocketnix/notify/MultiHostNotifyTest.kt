package dev.nickolaj.pocketnix.notify

import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.FakeAgent
import dev.nickolaj.pocketnix.agent.Wire
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiHostNotifyTest {
    private class FakeNotices : GuestNotices {
        val posted = CopyOnWriteArrayList<Pair<String, GuestNotification>>()
        val cancelled = CopyOnWriteArrayList<Pair<String, Long>>()

        override fun post(guest: String, n: GuestNotification, ask: Boolean): Boolean {
            posted += guest to n
            return true
        }

        override fun cancel(guest: String, id: Long) {
            cancelled += guest to id
        }

        override fun asks(guest: String): Set<Long> = emptySet()

        override fun notice(guest: String, title: String, body: String) {}

        override fun unanswered(guest: String) {}
    }

    @Test
    fun twoSimultaneouslyConnectedHostsDeliverNotificationsAndRouteAnswersSeparately() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val localAnswered = CopyOnWriteArrayList<String>()
        val deskAnswered = CopyOnWriteArrayList<String>()
        val localAgent = FakeAgent { c ->
            while (true) {
                val req = c.readJson() ?: break
                localAnswered += "${req.optString("type")}:${req.optLong("notification")}:${req.optString("key")}"
                c.send(JSONObject().put("type", req.optString("type")).put("id", req.optInt("id")))
            }
        }
        val deskAgent = FakeAgent { c ->
            while (true) {
                val req = c.readJson() ?: break
                deskAnswered += "${req.optString("type")}:${req.optLong("notification")}:${req.optString("key")}"
                c.send(JSONObject().put("type", req.optString("type")).put("id", req.optInt("id")))
            }
        }
        try {
            val notices = FakeNotices()
            val shared = NotifyFeature(notices)
            val localCtrl = ControlChannel(scope, "test").also { it.start(localAgent.dialer) }
            val deskCtrl = ControlChannel(scope, "test").also { it.start(deskAgent.dialer) }
            withTimeout(5_000) { localCtrl.link.filterIsInstance<ControlChannel.Link.Up>().first() }
            withTimeout(5_000) { deskCtrl.link.filterIsInstance<ControlChannel.Link.Up>().first() }

            val localAdapter = shared.sessionAdapter("local")
            val deskAdapter = shared.sessionAdapter("desk")
            shared.connect("local", localCtrl, scope)
            shared.connect("desk", deskCtrl, scope)

            localAdapter.events.getValue(Wire.TYPE_NOTIFY).invoke(JSONObject().put("type", Wire.TYPE_NOTIFY).put("notification", 11L).put("title", "From phone").put("body", "ok"))
            deskAdapter.events.getValue(Wire.TYPE_NOTIFY).invoke(JSONObject().put("type", Wire.TYPE_NOTIFY).put("notification", 22L).put("title", "From desk").put("body", "done"))

            assertEquals(listOf("local" to 11L, "desk" to 22L), notices.posted.map { it.first to it.second.id })

            shared.answer("local", 11L, "open")
            shared.answer("desk", 22L, "retry")

            val deadline = System.currentTimeMillis() + 5_000
            while ((localAnswered.isEmpty() || deskAnswered.isEmpty()) && System.currentTimeMillis() < deadline) Thread.sleep(10)
            assertTrue(localAnswered.contains("${Wire.TYPE_NOTIFY_ACTION}:11:open"))
            assertTrue(deskAnswered.contains("${Wire.TYPE_NOTIFY_ACTION}:22:retry"))

            localCtrl.stop()
            deskCtrl.stop()
        } finally {
            scope.cancel()
            localAgent.close()
            deskAgent.close()
        }
    }
}
