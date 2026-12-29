package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.FakeAgent
import dev.nickolaj.pocketnix.agent.FakeConn
import dev.nickolaj.pocketnix.agent.Refusal
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStore
import dev.nickolaj.pocketnix.core.HostKeyRefusal
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.engine.remote.SshKeys
import dev.nickolaj.pocketnix.engine.remote.watchDialer
import dev.nickolaj.pocketnix.notify.GuestNotices
import dev.nickolaj.pocketnix.notify.GuestNotification
import dev.nickolaj.pocketnix.notify.NotifyFeature
import java.io.Closeable
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A machine's agent, active or watched; an [old] one knows no watch stream. [greet] goes out with each watch's Hello. */
internal class MachineAgent(private val old: Boolean = false, port: Int = 0, private val greet: JSONObject? = null) : Closeable {
    /** The streams that are open, and all there ever were, by kind. */
    val open = CopyOnWriteArrayList<FakeConn>()
    val opened = CopyOnWriteArrayList<String>()
    val refused = AtomicInteger()

    /** The requests on a watch stream, by type. */
    val asked = CopyOnWriteArrayList<String>()

    @Volatile var sessions = JSONArray()

    private val agent = FakeAgent(
        refuse = { hello ->
            if (old && kind(hello) == Wire.STREAM_WATCH) {
                refused.incrementAndGet()
                Refusal("unknown stream \"watch\"", Wire.CODE_UNKNOWN_STREAM)
            } else {
                null
            }
        },
        answer = { hello -> if (kind(hello) == Wire.STREAM_PTY) mapOf("tab" to "agent-tab") else emptyMap() },
        onPort = port
    ) { c ->
        open += c
        opened += kind(c.hello)
        try {
            if (kind(c.hello) == Wire.STREAM_WATCH) greet?.let(c::send)
            while (kind(c.hello) == Wire.STREAM_PTY && c.input.read() >= 0) Unit
            while (true) {
                val req = c.readJson() ?: break
                val type = req.optString("type")
                if (kind(c.hello) == Wire.STREAM_WATCH) asked += type
                c.send(JSONObject().put("type", type).put("id", req.optInt("id")).apply { if (type == Wire.TYPE_SESSIONS) put("sessions", sessions) })
            }
        } finally {
            open -= c
        }
    }
    val port get() = agent.port

    private fun kind(hello: JSONObject) = hello.optString("stream")

    fun openNow(kind: String) = open.count { kind(it.hello) == kind }

    fun everOpened(kind: String) = opened.count { it == kind }

    override fun close() {
        agent.close()
        for (c in open) runCatching { c.input.close() }
    }
}

/** Which machines the app keeps a watch on, and what comes of it. */
class WatchesTest {
    private val files = Files.createTempDirectory("watches").toFile()
    private val phone = RigAgent()
    private val rig = VmRig(files, phone.dialer)
    private val agents = mutableListOf<MachineAgent>()
    private val watches get() = rig.vm.watches

    @After
    fun tearDown() {
        rig.close()
        phone.close()
        agents.forEach { it.close() }
        files.deleteRecursively()
    }

    private fun machine(old: Boolean = false, port: Int = 0, greet: JSONObject? = null) = MachineAgent(old, port, greet).also { agents += it }

    /** The push of a machine's one open question. */
    private fun asks(id: Int): JSONObject {
        val ask = JSONObject().put("notification", id).put("title", "Deploy?").put("actions", JSONArray().put(JSONObject().put("key", "yes").put("label", "Yes")))
        return JSONObject().put("type", Wire.TYPE_ASKS).put("asks", JSONArray().put(ask))
    }

    private fun add(port: Int, watch: Boolean = true): String = rig.onMain { rig.vm.active.add(GuestStore.tcpRecord("127.0.0.1", port).copy(watch = watch)) }.id

    private fun state(id: String) = watches.states.value[id]

    private fun awaitWatched(a: MachineAgent, id: String) = rig.await("the watch of $id, now ${state(id)}") { state(id) == WatchState.Up && a.openNow(Wire.STREAM_WATCH) == 1 }

    private fun awaitNotWatched(a: MachineAgent, id: String) = rig.await("the end of the watch of $id") { state(id) == null && a.openNow(Wire.STREAM_WATCH) == 0 }

    @Test
    fun onlyOptedInRemotesAreDialed() {
        val (desk, laptop) = machine() to machine()
        val id = add(desk.port)
        val other = add(laptop.port, watch = false)
        rig.boot()
        awaitWatched(desk, id)
        assertEquals(setOf(id), watches.states.value.keys)
        assertEquals("nothing but a watch", listOf(Wire.STREAM_WATCH), desk.opened.toList())
        assertEquals(emptyList<String>(), laptop.opened.toList())

        rig.onMain { rig.vm.active.setWatch(other, true) }
        awaitWatched(laptop, other)
    }

    /** A process started for a tile or a broadcast opens no ssh connection. */
    @Test
    fun nothingIsDialedBeforeResume() {
        val desk = machine()
        val id = add(desk.port)
        rig.await("the list to be seen") { rig.vm.guests.value.size == 2 }
        assertEquals(emptyMap<String, WatchState>(), watches.states.value)
        assertEquals(emptyList<String>(), desk.opened.toList())
        assertEquals(listOf("watch $id state=waiting"), rig.onMain { watches.dump() })
        rig.onMain { watches.resume() }
        awaitWatched(desk, id)
    }

    @Test
    fun aSessionTakesTheWatchsPlaceAndDisconnectingBringsItBack() {
        val (desk, laptop) = machine() to machine()
        val id = add(desk.port)
        val other = add(laptop.port)
        rig.onMain { watches.resume() }
        awaitWatched(desk, id)
        awaitWatched(laptop, other)

        rig.onMain { rig.vm.activate(id) }
        awaitNotWatched(desk, id)
        rig.await("the active link") { desk.openNow(Wire.STREAM_CONTROL) == 1 }
        assertEquals(listOf("watch $id state=active", "watch $other state=up"), rig.onMain { watches.dump() })
        rig.onMain { rig.vm.stop() }
        rig.await("the disconnect") { desk.openNow(Wire.STREAM_CONTROL) == 0 && !rig.vm.stopping.value }
        awaitWatched(desk, id)
        assertEquals("still in front", id, rig.vm.active.guest.value.id)

        rig.onMain { rig.vm.activate(other, connect = false) }
        rig.await("the other in front") { rig.vm.active.guest.value.id == other }
        awaitWatched(laptop, other)
        assertEquals("one before, one after", 2, desk.everOpened(Wire.STREAM_WATCH))
        assertEquals("a look at it changes nothing", 1, laptop.everOpened(Wire.STREAM_WATCH))
    }

    @Test
    fun aMachineJustDisconnectedIsLeftAlone() {
        val desk = machine()
        VmRig(Files.createTempDirectory("watch-rest").toFile(), phone.dialer, watchRestMs = 3_600_000).use { r ->
            val id = r.onMain { r.vm.active.add(GuestStore.tcpRecord("127.0.0.1", desk.port).copy(watch = true)) }.id
            r.onMain { r.vm.activate(id) }
            r.awaitUp()
            r.onMain { r.vm.stop() }
            r.await("the disconnect") { desk.openNow(Wire.STREAM_CONTROL) == 0 && !r.vm.stopping.value }
            r.onMain { r.vm.retryNow() }
            assertEquals(listOf("watch $id state=waiting"), r.onMain { r.vm.watches.dump() })
            assertEquals("no redial", 0, desk.everOpened(Wire.STREAM_WATCH))
            assertFalse("the service stays for the watch to come", r.vm.notice.value.off)
        }
    }

    @Test
    fun anOldAgentIsTooOldAndNotDialedAgain() {
        val desk = machine(old = true)
        val id = add(desk.port)
        rig.onMain { watches.resume() }
        rig.await("its refusal") { state(id) == WatchState.TooOld }
        assertEquals("it keeps nothing running", emptyList<GuestRecord.Remote>(), watches.running.value)
        rig.onMain { watches.retryNow() }
        // Past the first waits between dials, were there any.
        Thread.sleep(600)
        assertEquals(1, desk.refused.get())

        rig.onMain { rig.vm.active.setWatch(id, false) }
        rig.await("the watch to go") { state(id) == null }
        rig.onMain { rig.vm.active.setWatch(id, true) }
        rig.await("the user's own retry") { state(id) == WatchState.TooOld && desk.refused.get() > 1 }
    }

    @Test
    fun turningItOffDisconnects() {
        val desk = machine()
        val id = add(desk.port)
        rig.onMain { watches.resume() }
        awaitWatched(desk, id)
        rig.onMain { rig.vm.active.setWatch(id, false) }
        awaitNotWatched(desk, id)
        assertEquals(emptyList<GuestRecord.Remote>(), watches.running.value)
        assertEquals(emptyList<String>(), rig.onMain { watches.dump() })
    }

    @Test
    fun removingTheMachineDisconnects() {
        val desk = machine()
        val id = add(desk.port)
        rig.onMain { watches.resume() }
        awaitWatched(desk, id)
        assertTrue(rig.onMain { rig.vm.active.remove(id) })
        awaitNotWatched(desk, id)
    }

    @Test
    fun aFailedFirstDialIsTriedAgain() {
        val port = ServerSocket(0).use { it.localPort }
        val id = add(port)
        rig.onMain { watches.resume() }
        rig.await("the reason") { (state(id) as? WatchState.Unreachable)?.reason?.message?.contains("$port") == true }
        assertEquals("still trying", listOf(id), watches.running.value.map { it.id })
        val desk = machine(port = port)
        rig.onMain { rig.vm.retryNow() }
        awaitWatched(desk, id)
    }

    @Test
    fun aNewAddressIsWatchedInTheOldOnesPlace() {
        val (before, after) = machine() to machine()
        val id = add(before.port)
        rig.onMain { watches.resume() }
        awaitWatched(before, id)
        rig.onMain { rig.vm.active.edit((rig.vm.guests.value.single { it.id == id } as GuestRecord.Remote).copy(port = after.port)) }
        awaitWatched(after, id)
        rig.await("the old address let go") { before.openNow(Wire.STREAM_WATCH) == 0 }
    }

    /** The first pushes come with the Hello, and nothing keeps them for a late collector. */
    @Test
    fun aQuestionThatComesWithTheHelloIsTaken() {
        val desk = machine(greet = asks(7))
        add(desk.port)
        rig.onMain { watches.resume() }
        // This phone shows no notifications, which the machine is told of each question.
        rig.await("the question's answer") { Wire.TYPE_NOTIFY_CLOSED in desk.asked }
    }

    /** This phone shows no notifications, as after a no to Android's question. */
    @Test
    fun aQuestionNobodyCouldSeeIsSaidOnceInTheApp() {
        val desk = machine(greet = asks(7))
        add(desk.port)
        fun banner() = rig.vm.ui.banners.value.singleOrNull { it.id == BANNER_NOTIFICATIONS_OFF }
        assertNull(rig.onMain { banner() })
        rig.onMain { watches.resume() }
        rig.await("the banner") { banner()?.text?.contains("127.0.0.1:${desk.port}") == true }

        rig.onMain { banner()!!.actions.single { it.label == "Not now" }.run() }
        rig.await("it goes") { banner() == null }
        fun closed() = desk.asked.count { it == Wire.TYPE_NOTIFY_CLOSED }
        rig.await("the first one's answer") { closed() == 1 }
        desk.open.single { it.hello.optString("stream") == Wire.STREAM_WATCH }.send(asks(8))
        rig.await("the second one's answer") { closed() == 2 }
        assertNull("one banner, not one for each question", rig.onMain { banner() })
    }

    @Test
    fun sessionsAreNamedByWhatTheyRun() {
        val desk = machine()
        desk.sessions = JSONArray()
            .put(JSONObject().put("tab", "a"))
            .put(JSONObject().put("tab", "b").put("profile", "work"))
            .put(JSONObject().put("tab", "c").put("profile", "work").put("command", "htop\u001B[2J\n"))
        val id = add(desk.port)
        assertEquals("not watched yet", null, rig.onMain { watches.sessions(id) })
        rig.onMain { watches.resume() }
        awaitWatched(desk, id)
        assertEquals("unasked", emptyList<String>(), desk.asked.toList())
        assertEquals(listOf("shell", "work", "htop[2J"), rig.onMain { watches.sessions(id) })
    }

    /** Only a normal connect asks the user about a key, and its pin is what the watch then goes by. */
    @Test
    fun aRefusedHostKeyStopsIt() {
        SshFixture().use { machine ->
            VmRig(Files.createTempDirectory("watch-key").toFile(), phone.dialer, sshKeys = machine.keys).use { r ->
                val id = r.onMain { r.vm.active.add(machine.record.copy(hostKey = null, watch = true)) }.id
                r.onMain { r.vm.watches.resume() }
                r.await("the refusal") { r.vm.watches.states.value[id] is WatchState.Failed }
                assertEquals(emptyList<GuestRecord.Remote>(), r.vm.watches.running.value)
                assertEquals("it pins nothing", null, (r.vm.guests.value.single { it.id == id } as GuestRecord.Remote).hostKey)
                assertFalse("nothing reached the login", "Accepted publickey" in machine.sshd.log.readText())

                r.onMain { r.vm.active.pinHostKey(HostKeyRefusal(id, machine.record.host, machine.record.port, null, machine.sshd.fingerprint())) }
                r.await("the watch over ssh") { r.vm.watches.states.value[id] == WatchState.Up }
                assertTrue(machine.sshd.connected())
                r.onMain { r.vm.active.setWatch(id, false) }
                r.await("its end") { r.vm.watches.states.value.isEmpty() }
                r.await("the connection's end") { !machine.sshd.connected() }
            }
        }
    }

    /** The machine slept, say: nobody presses Connect on a phone in a pocket. */
    @Test
    fun aConnectThatFailedInFrontLeavesTheMachineWatched() {
        SshFixture().use { machine ->
            VmRig(Files.createTempDirectory("watch-asleep").toFile(), phone.dialer, sshKeys = machine.keys).use { r ->
                val id = r.onMain { r.vm.active.add(machine.record.copy(watch = true)) }.id
                r.onMain { r.vm.watches.resume() }
                r.await("the watch") { r.vm.watches.states.value[id] == WatchState.Up }
                val off = CopyOnWriteArrayList<Boolean>()
                val seen = CoroutineScope(Dispatchers.Unconfined).launch { r.vm.notice.collect { off += it.off } }

                machine.sshd.stop()
                r.onMain { r.vm.activate(id) }
                r.await("the failure") { r.vm.state.value is VmState.Failed }
                r.await("the watch's own try") { r.vm.watches.states.value[id] is WatchState.Unreachable }
                machine.sshd.start()
                r.onMain { r.vm.retryNow() }
                r.await("the watch, once the machine is back") { r.vm.watches.states.value[id] == WatchState.Up }
                assertTrue("only the watch asked again", r.vm.state.value is VmState.Failed)
                seen.cancel()
                assertFalse("the service stays for it: $off", true in off)
            }
        }
    }

    /** The switch is on the page that says why, and [ActiveGuest.setWatch] changes nothing of the connection. */
    @Test
    fun turningItOnOrOffInFrontKeepsWhyTheConnectFailed() {
        SshFixture().use { machine ->
            VmRig(Files.createTempDirectory("watch-failed").toFile(), phone.dialer, sshKeys = machine.keys).use { r ->
                machine.sshd.stop()
                val id = r.onMain { r.vm.active.add(machine.record) }.id
                r.onMain { r.vm.activate(id) }
                r.await("the failure") { r.vm.state.value is VmState.Failed }
                val failure = r.vm.state.value
                for (on in listOf(true, false)) {
                    assertTrue(r.onMain { r.vm.active.setWatch(id, on) })
                    assertEquals(failure, r.vm.active.engine.value.state.value)
                }
            }
        }
    }

    /** What the machine or this app refused stays refused, so the watch asks once and no more. */
    @Test
    fun aRefusedConnectIsntDialedOverAndOver() {
        SshFixture().use { machine ->
            VmRig(Files.createTempDirectory("watch-refused").toFile(), phone.dialer, immediate = true, sshKeys = machine.keys).use { r ->
                fun dials() = Regex("Connection from ").findAll(machine.sshd.log.readText()).count()
                val id = r.onMain { r.vm.active.add(machine.record.copy(hostKey = null, watch = true)) }.id
                val before = dials()
                r.onMain { r.vm.activate(id) }
                r.await("the refusal") { r.vm.state.value is VmState.Failed }
                r.await("the watch's word") { r.vm.watches.states.value[id] is WatchState.Failed }
                r.await("no service for it") { r.vm.notice.value.off }
                r.onMain { r.vm.retryNow() }
                // Past the first waits between dials, were there any.
                Thread.sleep(600)
                assertEquals("one for the connect, one for the watch", 2, dials() - before)

                r.onMain { r.vm.active.pinHostKey(HostKeyRefusal(id, machine.record.host, machine.record.port, null, machine.sshd.fingerprint())) }
                r.awaitUp()
                assertEquals("the confirmed key's connect, with no watch beside it", 3, dials() - before)
            }
        }
    }

    /** What [NotifyFeature] has on the phone, and how that came to be, as `post` and `cancel` lines. */
    private class Shade : GuestNotices {
        val log = LinkedBlockingQueue<String>()
        private val showing = mutableSetOf<Pair<String, Long>>()

        override fun post(guest: String, n: GuestNotification, ask: Boolean): Boolean {
            showing += guest to n.id
            return log.add("post $guest ${n.id}")
        }

        override fun cancel(guest: String, id: Long) {
            showing -= guest to id
            log += "cancel $guest $id"
        }

        override fun asks(guest: String): Set<Long> = showing.filter { it.first == guest }.map { it.second }.toSet()

        override fun notice(guest: String, title: String, body: String) = Unit

        override fun unanswered(guest: String) = Unit
    }

    /** The watches of a store of their own, over a shade that shows. [connected] is who has a session. */
    private class Questions : Closeable {
        private val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        private val scope = CoroutineScope(SupervisorJob() + dispatcher)
        private val connected = MutableStateFlow(emptySet<String>())
        private val shade = Shade()
        val store = GuestStore(Files.createTempDirectory("watch-questions").toFile(), "avf")
        private val notify = NotifyFeature(shade) { id -> (store.find(id) as? GuestRecord.Remote)?.watch == true }
        private val watches = onMain {
            Watches(store, notify, "test", scope, connected, restMs = 0) { r, onDial, onFatal -> watchDialer(r, debug = true, SshKeys { error("plain TCP") }, onDial, onFatal) }.also { it.resume() }
        }

        private fun <T> onMain(block: () -> T): T = runBlocking { withContext(dispatcher) { block() } }

        /** The next thing that happens in the shade. */
        fun next(): String? = shade.log.poll(10, TimeUnit.SECONDS)

        fun await(what: String, state: (WatchState?) -> Boolean, id: String) {
            val deadline = System.currentTimeMillis() + 10_000
            while (!onMain { state(watches.states.value[id]) }) {
                check(System.currentTimeMillis() < deadline) { "timed out waiting for $what" }
                Thread.sleep(5)
            }
        }

        /** A session with guest [id] begins, which has [asks] open. */
        fun connect(id: String, asks: JSONObject? = null) {
            onMain {
                connected.value = setOf(id)
                notify.connect(id, ControlChannel(scope, "test"), scope)
                asks?.let { notify.pushedConnected(id, it) }
            }
            await("the watch to make way", { it == null }, id)
        }

        /** As the features do for a Disconnect. */
        fun disconnect(id: String) = onMain {
            notify.disconnect(id, withdraw = true)
            connected.value = emptySet()
        }

        override fun close() {
            scope.cancel()
            dispatcher.close()
        }
    }

    /** With the switch off nothing could carry the answer; a connected guest has a link of its own for it. */
    @Test
    fun onlyTurningItOffOrRemovingItTakesItsQuestionsAway() {
        Questions().use { q ->
            val desk = GuestStore.tcpRecord("127.0.0.1", machine(greet = asks(7)).port).copy(watch = true)
            q.store.put(desk)
            assertEquals("post ${desk.id} 7", q.next())
            q.connect(desk.id)
            q.disconnect(desk.id)
            q.await("the next watch", { it == WatchState.Up }, desk.id)

            q.store.setWatch(desk.id, false)
            assertEquals("not taken away before", "cancel ${desk.id} 7", q.next())
            q.store.setWatch(desk.id, true)
            assertEquals("post ${desk.id} 7", q.next())
            q.store.remove(desk.id)
            assertEquals("cancel ${desk.id} 7", q.next())
        }
    }

    /** Taken away and posted again, it would ring again. */
    @Test
    fun aQuestionOfTheSessionStaysForTheWatchThatFollows() {
        val agent = machine(greet = asks(7))
        Questions().use { q ->
            val desk = GuestStore.tcpRecord("127.0.0.1", agent.port).copy(watch = false)
            q.store.put(desk)
            q.connect(desk.id, asks(7))
            assertEquals("post ${desk.id} 7", q.next())
            q.disconnect(desk.id)
            assertEquals("no watch follows", "cancel ${desk.id} 7", q.next())

            q.connect(desk.id, asks(7))
            assertEquals("post ${desk.id} 7", q.next())
            q.store.setWatch(desk.id, true)
            q.disconnect(desk.id)
            q.await("the watch", { it == WatchState.Up }, desk.id)
            agent.open.single { it.hello.optString("stream") == Wire.STREAM_WATCH }.send(asks(8))
            assertEquals("the same one until it's over", listOf("cancel ${desk.id} 7", "post ${desk.id} 8"), listOf(q.next(), q.next()))
        }
    }

    @Test
    fun aWatchThatEndsForGoodTakesTheQuestionsAway() {
        val agent = machine(old = true)
        Questions().use { q ->
            val desk = GuestStore.tcpRecord("127.0.0.1", agent.port).copy(watch = true)
            q.connect(desk.id, asks(7))
            assertEquals("post ${desk.id} 7", q.next())
            q.store.put(desk)
            q.disconnect(desk.id)
            q.await("its refusal", { it == WatchState.TooOld }, desk.id)
            assertEquals("cancel ${desk.id} 7", q.next())
        }
    }
}
