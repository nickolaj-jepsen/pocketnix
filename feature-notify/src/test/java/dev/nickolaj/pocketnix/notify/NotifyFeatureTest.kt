package dev.nickolaj.pocketnix.notify

import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.FakeAgent
import dev.nickolaj.pocketnix.agent.FakeConn
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.FeatureHarness
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
        override fun notice(guest: String, title: String, body: String) = log.put("notice $guest $title $body")
        override fun unanswered(guest: String) = log.put("unanswered $guest")
        fun next(): String? = log.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS)
    }

    private fun nextRequest(): JSONObject? = requests.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS)

    @Test
    fun pushesBecomeNotificationsAndAnswersReachTheGuestWhileAttached() {
        val notices = Notices()
        val feature = NotifyFeature(notices)
        harness.start(agent.dialer, listOf(feature))
        assertEquals("post local 7 Build [(ok, OK)]", notices.next())
        assertEquals("notice local Old agent", notices.next())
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

        assertEquals("notice local Old agent", notices.next())
        assertEquals("cancel local 7", notices.next())
        feature.answer("desk", 7, "ok")
        assertEquals("a chosen action says it reached nobody", "unanswered desk", notices.next())
        feature.answer("desk", 7, null)
        assertEquals("a dismissal has nothing to say", null, notices.log.poll())
        // The next request the agent sees is this one.
        feature.answer("local", 7, "after")
        assertEquals("after", nextRequest()!!.getString("key"))
    }

    /** An agent whose control streams take what the test sends, put the answers in [requests], and refuse them with [refusing] while that is set. */
    private class Asker(private val requests: LinkedBlockingQueue<JSONObject>) : Closeable {
        private val conns = LinkedBlockingQueue<FakeConn>()

        @Volatile var refusing: String? = null

        /** It reads requests and answers none but pings. */
        @Volatile var silent = false
        private val agent = FakeAgent { c ->
            if (c.hello.optString("stream") != Wire.STREAM_CONTROL) return@FakeAgent
            conns.put(c)
            while (true) {
                val req = c.readJson() ?: break
                val type = req.optString("type")
                if (silent && type != Wire.TYPE_PING) continue
                val code = refusing.takeIf { type != Wire.TYPE_PING }
                if (code != null) c.sendError("no", code, req.getInt("id")) else c.send(JSONObject().put("type", type).put("id", req.getInt("id")))
                // Last, so what a test sends once it has the request follows its answer.
                if (type != Wire.TYPE_PING) requests.put(req)
            }
        }
        val dialer get() = agent.dialer

        fun connected(): FakeConn = conns.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS)!!
        override fun close() = agent.close()
    }

    private fun FakeConn.push(vararg ids: Long) = send(asks(*ids))

    @Test
    fun aQuestionIsPostedOnceAndWithdrawnWhenItLeavesTheList() = Asker(requests).use { asker ->
        val notices = Notices()
        harness.start(asker.dialer, listOf(NotifyFeature(notices)))
        val c = asker.connected()
        c.push(1)
        c.push(1, 2)
        c.push(2)
        assertEquals(listOf("ask local 1 Q []", "ask local 2 Q []", "cancel local 1"), List(3) { notices.next() })
    }

    @Test
    fun aQuestionLeftInTheShadeIsWithdrawnOnConnect() = Asker(requests).use { asker ->
        val notices = Notices()
        notices.shade["local"] = setOf(1, 2)
        notices.shade["desk"] = setOf(3)
        harness.start(asker.dialer, listOf(NotifyFeature(notices)))
        asker.connected().push(2, 4)
        assertEquals("only the one that ended, and the one still open isn't posted again", listOf("cancel local 1", "ask local 4 Q []"), List(2) { notices.next() })
    }

    @Test
    fun anAnsweredQuestionIsNotPostedAgainByTheNextPush() = Asker(requests).use { asker ->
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
    fun anAnswerThatDidNotGetThroughComesBack() = Asker(requests).use { asker ->
        val notices = Notices()
        val feature = NotifyFeature(notices)
        harness.start(asker.dialer, listOf(feature))
        val c = asker.connected()
        c.push(1)
        assertEquals("ask local 1 Q []", notices.next())
        asker.refusing = Wire.CODE_INVALID
        harness.onHost { feature.answer("local", 1, "allow") }
        assertEquals("allow", nextRequest()!!.getString("key"))
        assertEquals("the user hears of it", "unanswered local", notices.next())
        c.push(1)
        assertEquals("ask local 1 Q []", notices.next())
    }

    @Test
    fun aChosenActionThatFailsSaysSo() = Asker(requests).use { asker ->
        val notices = Notices()
        val feature = NotifyFeature(notices)
        harness.start(asker.dialer, listOf(feature))
        // Once it shows, the feature is attached.
        asker.connected().push(9)
        assertEquals("ask local 9 Q []", notices.next())
        asker.refusing = Wire.CODE_INVALID
        // Only the chosen action's failure has something to say, so it's the first notice.
        harness.onHost { feature.answer("local", 1, null) }
        harness.onHost { feature.answer("local", 2, "ok") }
        assertEquals("unanswered local", notices.next())
        assertEquals(listOf(1L, 2L), List(2) { nextRequest()!!.getLong("notification") })

        asker.refusing = Wire.CODE_UNKNOWN_REQUEST
        harness.onHost { feature.answer("local", 3, "ok") }
        assertEquals(3L, nextRequest()!!.getLong("notification"))
        // An action goes unsent once the agent has said it doesn't know them.
        harness.onHost { feature.answer("local", 4, "ok") }
        harness.onHost { runCatching { harness.control.call(JSONObject().put("type", "after")) } }
        harness.onHost {}
        assertEquals("an older agent's lack isn't news", null, notices.log.poll())
    }

    @Test
    fun aChosenActionWhoseLinkEndsAtOnceSaysSo() = Asker(requests).use { asker ->
        // An answer that beats the link's end leaves nothing to say.
        asker.silent = true
        val notices = Notices()
        val feature = NotifyFeature(notices)
        Watched(asker).use { desk ->
            val scope = CoroutineScope(harness.scope.coroutineContext + SupervisorJob())
            harness.onHost {
                feature.watch("desk", desk.control, scope)
                feature.answer("desk", 1, "ok")
                feature.unwatch("desk")
                scope.cancel()
            }
            assertEquals("unanswered desk", notices.next())
        }
    }

    /** A link of its own to [asker], as a watched guest's. */
    private class Watched(asker: Asker) : Closeable {
        private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val control = ControlChannel(io, "test")

        init {
            control.start(asker.dialer)
            asker.connected()
            runBlocking { withTimeout(FeatureHarness.TIMEOUT_MS) { control.link.first { it is ControlChannel.Link.Up } } }
        }

        override fun close() {
            control.stop()
            io.cancel()
        }
    }

    /** [test] with the local guest active on [asker], and "desk" watched on an agent whose requests go to the last argument. */
    private fun withWatchedDesk(test: (NotifyFeature, Notices, Asker, LinkedBlockingQueue<JSONObject>) -> Unit) {
        val notices = Notices()
        notices.shade["desk"] = setOf(3)
        val feature = NotifyFeature(notices)
        val deskRequests = LinkedBlockingQueue<JSONObject>()
        Asker(requests).use { asker ->
            harness.start(asker.dialer, listOf(feature))
            Asker(deskRequests).use { agent ->
                Watched(agent).use { desk ->
                    harness.onHost { feature.watch("desk", desk.control, harness.scope) }
                    test(feature, notices, asker, deskRequests)
                }
            }
        }
    }

    private fun notify(id: Long) = JSONObject().put("type", Wire.TYPE_NOTIFY).put("notification", id).put("title", "N")

    private fun asks(vararg ids: Long) = JSONObject().put("type", Wire.TYPE_ASKS).put("asks", JSONArray(ids.map { notify(it).put("title", "Q") }))

    @Test
    fun aWatchedGuestsAnswerGoesToThatGuest() = withWatchedDesk { feature, notices, asker, deskRequests ->
        // Once it shows, the feature is attached.
        asker.connected().push(9)
        assertEquals("ask local 9 Q []", notices.next())
        harness.onHost {
            feature.pushed("desk", notify(7))
            feature.pushed("desk", JSONObject().put("type", Wire.TYPE_NOTIFY_CLOSE).put("notification", 8))
            feature.answer("desk", 7, "ok")
            feature.answer("local", 7, "mine")
        }
        assertEquals(listOf("post desk 7 N []", "cancel desk 8"), List(2) { notices.next() })
        assertEquals("ok", deskRequests.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS)!!.getString("key"))
        assertEquals("mine", nextRequest()!!.getString("key"))
        assertEquals("and to no other", 0, requests.size + deskRequests.size)
    }

    @Test
    fun anActiveGuestSurvivesItsWatchsEnd() = withWatchedDesk { feature, notices, asker, deskRequests ->
        val c = asker.connected()
        c.push(1)
        assertEquals("ask local 1 Q []", notices.next())
        notices.shade["local"] = setOf(1)
        harness.onHost {
            // As when a watched guest has just become the active one.
            feature.watch("local", harness.control, harness.scope)
            feature.unwatch("local", withdraw = true)
            feature.answer("local", 1, "allow")
        }
        assertEquals("allow", nextRequest()!!.getString("key"))
        assertEquals("its question stays up", null, notices.log.poll())
        assertEquals(0, deskRequests.size)
    }

    @Test
    fun aWatchedGuestsOtherPushesAreIgnored() = withWatchedDesk { feature, notices, _, _ ->
        harness.onHost {
            for (type in listOf(Wire.TYPE_GUEST_CLIPBOARD, Wire.TYPE_OPEN, Wire.TYPE_WAKE, Wire.TYPE_CONFIG)) {
                feature.pushed("desk", notify(1).put("type", type).put("text", "x").put("url", "https://nixos.org"))
            }
            // Without an id it would show as the active guest's.
            feature.pushed("desk", JSONObject().put("type", Wire.TYPE_NOTIFY).put("title", "nixos"))
            feature.pushed("laptop", notify(1))
            feature.pushed("laptop", asks(1))
            feature.unwatch("desk")
            feature.pushed("desk", notify(1))
        }
        assertEquals(null, notices.log.poll())
    }

    @Test
    fun aWatchedGuestsQuestionsFollowItsList() = withWatchedDesk { feature, notices, _, _ ->
        harness.onHost { feature.pushed("desk", asks(4)) }
        assertEquals("the one an earlier process left has ended", listOf("cancel desk 3", "ask desk 4 Q []"), List(2) { notices.next() })
    }

    @Test
    fun switchingTheWatchOffWithdrawsItsQuestions() = withWatchedDesk { feature, notices, _, _ ->
        harness.onHost { feature.pushed("desk", asks(3, 4)) }
        assertEquals("ask desk 4 Q []", notices.next())
        harness.onHost { feature.unwatch("desk") }
        assertEquals("a watch that ends for another link keeps them", null, notices.log.poll())
        harness.onHost { feature.unwatch("desk", withdraw = true) }
        assertEquals(setOf("cancel desk 3", "cancel desk 4"), setOf(notices.next(), notices.next()))
        assertEquals(null, notices.log.poll())

        notices.shade["laptop"] = setOf(9)
        harness.onHost { feature.unwatch("laptop", withdraw = true) }
        assertEquals("an earlier process's too, never watched in this one", "cancel laptop 9", notices.next())
    }

    @Test
    fun aGuestThatIsForgottenLeavesNoQuestionWhateverItsLink() = withWatchedDesk { feature, notices, asker, _ ->
        asker.connected().push(1)
        assertEquals("ask local 1 Q []", notices.next())
        notices.shade["laptop"] = setOf(9)
        harness.onHost {
            feature.forget("local")
            feature.forget("desk")
            feature.forget("laptop")
        }
        assertEquals("connected, watched and an earlier process's", listOf("cancel local 1", "cancel desk 3", "cancel laptop 9"), List(3) { notices.next() })
        assertEquals(null, notices.log.poll())
    }

    @Test
    fun whatShowsAQuestionHearsOfItsEnd() = withWatchedDesk { feature, notices, _, _ ->
        val over = LinkedBlockingQueue<String>()
        notices.shade["desk"] = setOf(3, 4, 5)
        harness.onHost {
            feature.pushed("desk", asks(3, 4, 5))
            for (id in 3L..4L) feature.whenOver("desk", id) { over += "desk $id" }
            feature.whenOver("desk", 5) { over += "closed" }.close()
            feature.pushed("desk", asks(4))
        }
        assertEquals("as when it's answered in the terminal", listOf("desk 3"), over.toList())
        harness.onHost { feature.unwatch("desk", withdraw = true) }
        assertEquals("nothing can answer it now", listOf("desk 3", "desk 4"), over.toList())
    }

    @Test
    fun aQuestionThatEndedBeforeItWasShownSaysSoAtOnce() = withWatchedDesk { feature, notices, _, _ ->
        val over = LinkedBlockingQueue<String>()
        notices.shade["laptop"] = setOf(9)
        harness.onHost {
            feature.pushed("desk", asks())
            // Android may still list it.
            feature.whenOver("desk", 3) { over += "desk 3" }
            feature.whenOver("laptop", 8) { over += "laptop 8" }
            feature.whenOver("laptop", 9) { over += "an earlier process's, which may be open yet" }
            notices.shade["desk"] = setOf(3, 4)
            feature.pushed("desk", asks(4))
            feature.unwatch("desk", withdraw = true)
            feature.whenOver("desk", 4) { over += "desk 4, withdrawn with its watch" }
        }
        assertEquals(listOf("desk 3", "laptop 8", "desk 4, withdrawn with its watch"), over.toList())
    }

    @Test
    fun aWatchThatTookOverKeepsTheQuestions() = withWatchedDesk { feature, notices, asker, _ ->
        asker.connected().push(1)
        assertEquals("ask local 1 Q []", notices.next())
        notices.shade["local"] = setOf(1)
        harness.onHost {
            feature.watch("local", harness.control, harness.scope)
            feature.detach(closeWindows = true)
        }
        assertEquals(null, notices.log.poll())
    }

    /** Android withdraws a notification after [GuestNotices.cancel] returns, so [Notices.shade] still has it here. */
    @Test
    fun aWatchRightAfterAWithdrawalPostsTheOpenQuestionsAgain() = withWatchedDesk { feature, notices, asker, _ ->
        asker.connected().push(1)
        assertEquals("ask local 1 Q []", notices.next())
        notices.shade["local"] = setOf(1)
        harness.onHost {
            feature.detach(closeWindows = true)
            feature.watch("local", harness.control, harness.scope)
            feature.pushed("local", asks(1))
        }
        assertEquals("as when its guest is left for another", listOf("cancel local 1", "ask local 1 Q []"), List(2) { notices.next() })

        harness.onHost {
            feature.unwatch("desk", withdraw = true)
            feature.watch("desk", harness.control, harness.scope)
            feature.pushed("desk", asks(3))
        }
        assertEquals("as when its switch goes off and on", listOf("cancel desk 3", "ask desk 3 Q []"), List(2) { notices.next() })
        harness.onHost {
            feature.watch("desk", harness.control, harness.scope)
            feature.pushed("desk", asks(3))
        }
        assertEquals("one posted since isn't posted twice", null, notices.log.poll())
    }

    @Test
    fun stoppingTheActiveGuestKeepsAWatchedOnesQuestions() = withWatchedDesk { feature, notices, asker, _ ->
        asker.connected().push(1)
        assertEquals("ask local 1 Q []", notices.next())
        harness.onHost { feature.pushed("desk", asks(3, 4)) }
        assertEquals("ask desk 4 Q []", notices.next())
        harness.onHost { feature.detach(closeWindows = true) }
        assertEquals("cancel local 1", notices.next())
        assertEquals(null, notices.log.poll())
    }

    @Test
    fun aQuestionAndroidWontShowIsClosed() = Asker(requests).use { asker ->
        val notices = Notices()
        notices.showing = false
        harness.start(asker.dialer, listOf(NotifyFeature(notices)))
        asker.connected().push(1)
        val closed = nextRequest()!!
        assertEquals(Wire.TYPE_NOTIFY_CLOSED, closed.getString("type"))
        assertEquals(1L, closed.getLong("notification"))
    }

    @Test
    fun stoppingTheGuestWithdrawsItsQuestionsAlsoAfterADrop() = Asker(requests).use { asker ->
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
