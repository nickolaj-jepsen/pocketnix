package dev.nickolaj.pocketnix.forward

import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.agent.FakeAgent
import dev.nickolaj.pocketnix.agent.FakeConn
import dev.nickolaj.pocketnix.agent.Forward
import dev.nickolaj.pocketnix.agent.PortListeners
import dev.nickolaj.pocketnix.agent.Protocol
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.EngineCapabilities
import dev.nickolaj.pocketnix.core.FakeContext
import dev.nickolaj.pocketnix.core.Feature
import dev.nickolaj.pocketnix.core.FeatureHarness
import dev.nickolaj.pocketnix.core.FeatureHost
import dev.nickolaj.pocketnix.core.GuestRecord
import java.io.DataInputStream
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// A guest on this phone, whose module may open its ports.
private val ON_PHONE = EngineCapabilities.REMOTE.copy(power = true, localDisk = true)

/** [ForwardFeature]'s forwards and offers against a stand-in agent. */
class ForwardFeatureTest {
    private val harness = FeatureHarness()
    private val agents = mutableListOf<FakeAgent>()

    @After
    fun tearDown() {
        harness.close()
        agents.forEach { it.close() }
    }

    /** Records the offers it is asked to show and withdraw. */
    private class Notices : OfferNotices {
        val log = LinkedBlockingQueue<String>()
        override val shown = MutableStateFlow(emptyList<PortOffer>())
        override fun post(offers: List<PortOffer>) = offers.forEach { log.put("post ${it.port}") }
        override fun cancel(guest: String, ports: Collection<Int>) = ports.forEach { log.put("cancel $it") }
        fun next(): String? = log.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS)
    }

    /** Sees the listeners the way [ForwardFeature] would; listed after it, it does so after the feature's own collector has. */
    private class ListenersSeen : Feature {
        override val id = "listeners-seen"

        @Volatile var seen = false

        override fun attach(host: FeatureHost, scope: CoroutineScope) {
            scope.launch {
                combine(host.control.portListeners, host.control.config) { listeners, _ -> listeners }.first { it != null }
                seen = true
            }
        }

        override fun detach(closeWindows: Boolean) {}
    }

    /** Records each apply that opens forwards or closes them all, and holds them on [holdOpens] and [holdCloses] first. */
    private class GatedForwards : PortForwards("test") {
        @Volatile var holdOpens = CountDownLatch(0)

        @Volatile var holdCloses = CountDownLatch(0)
        val opening = CountDownLatch(1)
        val log = LinkedBlockingQueue<String>()

        @Volatile var closedOn: Thread? = null

        override fun apply(forwards: List<Forward>, dialer: AgentDialer?): List<String> {
            if (dialer == null) {
                holdCloses.await()
                closedOn = Thread.currentThread()
                return super.apply(forwards, null).also { log.put("close") }
            }
            if (forwards.isEmpty()) return super.apply(forwards, dialer)
            opening.countDown()
            holdOpens.await()
            return super.apply(forwards, dialer).also { log.put("open") }
        }

        fun next(): String? = log.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS)
    }

    /** An agent whose config names one forward from [phonePort]. */
    private fun forwarding(phonePort: Int) = FakeAgent { c ->
        if (c.hello.optString("stream") == Wire.STREAM_CONTROL) {
            control(c, JSONObject().put("type", Wire.TYPE_CONFIG).put("forwards", JSONArray().put(JSONObject().put("name", "web").put("guestPort", 80).put("hostPort", phonePort))))
        }
    }.also { agents += it }

    private fun feature(notices: OfferNotices = Notices(), forwards: PortForwards = PortForwards("test")) = ForwardFeature(forwards, notices, harness.scope)

    private fun canConnect(address: String, port: Int) = runCatching { Socket(address, port).close() }.isSuccess

    // Any other loopback address reaches a socket on every address, and not one on 127.0.0.1.
    private fun onEveryAddress(port: Int) = canConnect("127.0.0.2", port)

    private val snapshots = LinkedBlockingQueue<JSONObject>()

    /** An agent with config [forwards] that pushes what's put in [snapshots]. */
    private fun pushing(forwards: JSONArray = JSONArray()) = FakeAgent { c ->
        if (c.hello.optString("stream") == Wire.STREAM_CONTROL) {
            c.send(JSONObject().put("type", Wire.TYPE_CONFIG).put("forwards", forwards))
            while (true) c.send(snapshots.take())
        }
    }.also { agents += it }

    private fun listeners(lan: Boolean, vararg ports: Int) = JSONObject().put("type", Wire.TYPE_PORT_LISTENERS).put("lan", lan).put("ports", JSONArray(ports.toList()))

    // Below the ports the system hands out (`ip_local_port_range`), as another test's socket could get one before the forward does.
    private fun freePort(): Int = generateSequence { Random.nextInt(20_000, 30_000) }.first { port ->
        runCatching { ServerSocket(port, 1, bindAddress(lan = false)).close() }.isSuccess
    }

    /** A remote's config opens nothing: its forward waits for an Allow, and then stays on the loopback though it asked for every address. */
    @Test
    fun aRemotesModuleForwardIsOfferedAndNeverLeavesTheLoopback() {
        val wanted = freePort()
        val forwards = JSONArray().put(JSONObject().put("name", "web").put("guestPort", 8123).put("hostPort", wanted).put("lan", true))
        val notices = LanNotices()
        val feature = feature(notices)
        harness.start(pushing(forwards).dialer, listOf(feature), capabilities = EngineCapabilities.REMOTE)

        assertEquals(Triple(8123, wanted, false), notices.next())
        assertEquals("nothing listens unasked", false, canConnect("127.0.0.1", wanted))

        harness.onHost { feature.answerOffer(8123, allow = true) }
        harness.awaitTrue("the forward to listen") { feature.listeningForwards().any { it.hostPort == wanted } }
        assertEquals(true, canConnect("127.0.0.1", wanted))
        assertEquals(false, onEveryAddress(wanted))
    }

    @Test
    fun aRemotesOfferedListenerStaysOnTheLoopbackThoughItAsksForEveryAddress() {
        val port = freePort()
        val notices = LanNotices()
        val feature = feature(notices)
        harness.start(pushing().dialer, listOf(feature), capabilities = EngineCapabilities.REMOTE)
        snapshots.put(listeners(true, port))

        assertEquals("the offer says the loopback", Triple(port, port, false), notices.next())
        harness.onHost { feature.answerOffer(port, allow = true) }
        harness.awaitTrue("the forward to listen") { feature.listeningForwards().any { it.hostPort == port } }
        assertEquals(false, onEveryAddress(port))
    }

    /** The phone's own guest keeps its option: only the module can ask for it. */
    @Test
    fun aLocalGuestsModuleForwardStillBindsAsItAsks() {
        val port = freePort()
        val forwards = JSONArray().put(JSONObject().put("name", "web").put("guestPort", 80).put("hostPort", port).put("lan", true))
        val feature = feature()
        harness.start(pushing(forwards).dialer, listOf(feature), capabilities = ON_PHONE)
        harness.awaitTrue("the forward to listen") { feature.listeningForwards().any { it.hostPort == port } }
        assertEquals(true, onEveryAddress(port))
    }

    /** An Allow is for what the notification said: the agent changing its mind afterwards rebinds nothing. */
    @Test
    fun anAllowedForwardKeepsTheAddressItWasAllowedOn() {
        for (capabilities in listOf(ON_PHONE, EngineCapabilities.REMOTE)) {
            val h = FeatureHarness()
            try {
                val port = freePort()
                val notices = LanNotices()
                val queue = LinkedBlockingQueue<JSONObject>()
                val agent = FakeAgent { c ->
                    if (c.hello.optString("stream") == Wire.STREAM_CONTROL) {
                        c.send(JSONObject().put("type", Wire.TYPE_CONFIG))
                        while (true) c.send(queue.take())
                    }
                }.also { agents += it }
                val feature = ForwardFeature(PortForwards("test"), notices, h.scope)
                h.start(agent.dialer, listOf(feature), capabilities = capabilities)
                queue.put(listeners(false, port))
                notices.next()
                h.onHost { feature.answerOffer(port, allow = true) }
                h.awaitTrue("the forward to listen") { feature.listeningForwards().any { it.hostPort == port } }

                queue.put(listeners(true, port))
                h.awaitTrue("the snapshot to arrive") { feature.offers.value.lan == (capabilities == ON_PHONE) }
                assertEquals(false, onEveryAddress(port))
                assertEquals(true, canConnect("127.0.0.1", port))
            } finally {
                h.close()
            }
        }
    }

    /** An offer that changed asks again, and a tap on the old notification allows nothing. */
    @Test
    fun anOfferThatChangesAddressAsksAnew() {
        val port = freePort()
        val notices = LanNotices()
        val feature = feature(notices)
        harness.start(pushing().dialer, listOf(feature), capabilities = ON_PHONE)
        snapshots.put(listeners(false, port))
        assertEquals(Triple(port, port, false), notices.next())

        snapshots.put(listeners(true, port))
        assertEquals(Triple(port, port, true), notices.next())

        val stale = runCatching { harness.onHost { feature.answerOffer(port, allow = true, shownLan = false) } }
        assertTrue(stale.isFailure)
        assertEquals(ForwardOffers.State.OFFERED, feature.offers.value.offers[port]?.state)
        harness.onHost { feature.answerOffer(port, allow = true, shownLan = true) }
        harness.awaitTrue("the forward to listen") { feature.listeningForwards().any { it.hostPort == port } }
        assertEquals(true, onEveryAddress(port))
    }

    /** However long a machine's config, it gets as many offers as a snapshot may name, and only for ports that exist. */
    @Test
    fun aRemotesModuleForwardsAreCappedAndRangeChecked() {
        val forwards = JSONArray()
        for (bad in listOf(0, -5, 70000)) forwards.put(JSONObject().put("name", "bad").put("guestPort", bad).put("hostPort", 8000))
        for (port in 20000 until 23000) forwards.put(JSONObject().put("name", "x").put("guestPort", port).put("hostPort", port))
        val feature = feature(LanNotices())
        harness.start(pushing(forwards).dialer, listOf(feature), capabilities = EngineCapabilities.REMOTE)
        harness.awaitTrue("the offers") { feature.offers.value.offers.isNotEmpty() }
        assertEquals(PortListeners.MAX_PORTS, feature.offers.value.offers.size)
        assertTrue(feature.offers.value.offers.keys.all { it in 20000 until 23000 })
    }

    @Test
    fun aForwardGoneFromARemotesConfigIsNoLongerOffered() {
        val config = LinkedBlockingQueue<JSONObject>()
        val agent = FakeAgent { c ->
            if (c.hello.optString("stream") == Wire.STREAM_CONTROL) {
                while (true) c.send(config.take())
            }
        }.also { agents += it }
        val port = freePort()
        val feature = feature(LanNotices())
        harness.start(agent.dialer, listOf(feature), capabilities = EngineCapabilities.REMOTE)
        config.put(JSONObject().put("type", Wire.TYPE_CONFIG).put("forwards", JSONArray().put(JSONObject().put("name", "web").put("guestPort", port).put("hostPort", port))))
        harness.awaitTrue("the offer") { port in feature.offers.value.offers }
        config.put(JSONObject().put("type", Wire.TYPE_CONFIG).put("forwards", JSONArray()))
        harness.awaitTrue("it withdrawn") { port !in feature.offers.value.offers }
    }

    /** A tap can land after a switch; another guest's offer of that port isn't what it answered. */
    @Test
    fun anAnswerForAnotherGuestAllowsNothing() {
        val port = freePort()
        val feature = feature(LanNotices())
        harness.start(pushing().dialer, listOf(feature), capabilities = ON_PHONE)
        snapshots.put(listeners(false, port))
        harness.awaitTrue("the offer") { port in feature.offers.value.offers }
        assertTrue(runCatching { harness.onHost { feature.answerOffer(port, allow = true, guest = "desk") } }.isFailure)
        assertEquals(ForwardOffers.State.OFFERED, feature.offers.value.offers[port]?.state)
        harness.onHost { feature.answerOffer(port, allow = true, guest = GuestRecord.LOCAL_ID) }
        assertEquals(ForwardOffers.State.ALLOWED, feature.offers.value.offers[port]?.state)
    }

    /** A guest of its own beside [harness]'s, whose offers are on the same [board] and forwards in the same [registry]. */
    private inner class Beside(name: String, private val board: OfferNotices, registry: PortRegistry) : AutoCloseable {
        val record = MutableStateFlow<GuestRecord>(GuestRecord.Remote(name.lowercase(), name, GuestRecord.Transport.SSH, "h", 22, "me", "", null))
        val pushes = LinkedBlockingQueue<JSONObject>()
        private val host = FeatureHarness()
        val feature = ForwardFeature(PortForwards("test"), board, host.scope, registry = registry)

        init {
            val agent = FakeAgent { c ->
                if (c.hello.optString("stream") == Wire.STREAM_CONTROL) {
                    c.send(JSONObject().put("type", Wire.TYPE_CONFIG))
                    while (true) c.send(pushes.take())
                }
            }.also { agents += it }
            host.start(agent.dialer, listOf(feature), guest = record)
        }

        fun offer(port: Int): PortOffer? = board.shown.value.find { it.isOf(record.value.id, port) }

        /** What the notice says Allow opens for [port], once it does. */
        fun named(port: Int): Int {
            host.awaitTrue("the offer of $port") { offer(port) != null }
            return offer(port)!!.phonePort!!
        }

        fun allow(port: Int) = host.onHost { feature.answerOffer(port, allow = true, shownLan = false) }

        fun await(what: String, condition: () -> Boolean) = host.awaitTrue(what, condition)

        override fun close() = host.close()
    }

    private fun board(): OfferNotices = OfferNotifications(FakeContext(File("unused")))

    @Test
    fun twoHostsOffersOfOnePortNameThePhonePortsTheyOpen() {
        val port = freePort()
        val board = board()
        val registry = PortRegistry()
        Beside("Laptop", board, registry).use { laptop ->
            Beside("Desk", board, registry).use { desk ->
                laptop.pushes.put(listeners(false, port))
                desk.pushes.put(listeners(false, port))
                val named = listOf(laptop.named(port), desk.named(port))
                assertEquals("each names its own", 2, named.toSet().size)

                laptop.allow(port)
                laptop.await("the first forward") { laptop.feature.listeningForwards().isNotEmpty() }
                assertEquals("the other offer still says", named[1], desk.named(port))
                desk.allow(port)
                desk.await("the second forward") { desk.feature.listeningForwards().isNotEmpty() }
                assertEquals(named, listOf(laptop, desk).map { it.feature.listeningForwards().single().hostPort })
            }
        }
    }

    @Test
    fun anOfferNamesAnotherPhonePortOnceAnotherHostListensOnIts() {
        val port = freePort()
        val registry = PortRegistry()
        Beside("Desk", board(), registry).use { desk ->
            desk.pushes.put(listeners(false, port))
            assertEquals(port, desk.named(port))
            registry.update(GuestRecord.Local("Pixel", "avf"), listOf(Forward("web", 80, port, lan = false)))
            desk.await("another phone port") { desk.offer(port)?.phonePort != port }
        }
    }

    /** Another app took it, which nothing tells the app of before the Allow. */
    @Test
    fun anAllowOfAPhonePortInUseByNowOpensNoOther() {
        val port = freePort()
        Beside("Desk", board(), PortRegistry()).use { desk ->
            desk.pushes.put(listeners(false, port))
            assertEquals(port, desk.named(port))
            ServerSocket(port, 1, bindAddress(lan = false)).use {
                assertTrue(runCatching { desk.allow(port) }.isFailure)
                desk.await("the offer to name another") { desk.offer(port)?.let { it.failure != null && it.phonePort != port } == true }
                assertTrue(desk.feature.listeningForwards().isEmpty())
            }
        }
    }

    @Test
    fun aRenamedHostsOffersHaveItsNewName() {
        val port = freePort()
        Beside("Desk", board(), PortRegistry()).use { desk ->
            desk.pushes.put(listeners(false, port))
            desk.named(port)
            desk.record.value = (desk.record.value as GuestRecord.Remote).copy(name = "Work")
            desk.await("the new name") { desk.offer(port)?.guest?.name == "Work" }
        }
    }

    /** Records each offer's guest port, phone port and address as the notification would say them. */
    private class LanNotices : OfferNotices {
        val log = LinkedBlockingQueue<Triple<Int, Int?, Boolean>>()
        override val shown = MutableStateFlow(emptyList<PortOffer>())
        override fun post(offers: List<PortOffer>) = offers.forEach { log.put(Triple(it.port, it.phonePort, it.lan)) }
        override fun cancel(guest: String, ports: Collection<Int>) {}
        fun next(): Triple<Int, Int?, Boolean>? = log.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS)
    }

    /** A control stream that pushes [pushes], then answers nothing. */
    private fun control(c: FakeConn, vararg pushes: JSONObject) {
        pushes.forEach(c::send)
        while (c.readJson() != null) Unit
    }

    @Test
    fun aModuleForwardRelaysToTheGuestUntilTheGuestStops() {
        val phonePort = freePort()
        val received = LinkedBlockingQueue<String>()
        val ended = CountDownLatch(1)
        val forwards = JSONArray().put(JSONObject().put("name", "web").put("guestPort", 80).put("hostPort", phonePort))
        val agent = FakeAgent { c ->
            when (c.hello.optString("stream")) {
                Wire.STREAM_CONTROL -> control(c, JSONObject().put("type", Wire.TYPE_CONFIG).put("forwards", forwards))

                Wire.STREAM_FORWARD -> {
                    val data = ByteArray(2).also { DataInputStream(c.input).readFully(it) }
                    received.put("${c.hello.optInt("port")} ${String(data)}")
                    if (c.input.read() < 0) ended.countDown()
                }
            }
        }.also { agents += it }
        val feature = feature()
        harness.start(agent.dialer, listOf(feature), capabilities = ON_PHONE)
        harness.awaitTrue("the forward to listen") { feature.listeningForwards().any { it.hostPort == phonePort } }

        Socket("127.0.0.1", phonePort).use { client ->
            client.getOutputStream().write("hi".toByteArray())
            assertEquals("80 hi", received.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS))
            harness.running.value = false
            assertTrue("the forward stream ended", ended.await(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS))
            assertEquals(-1, client.getInputStream().read())
        }
        harness.awaitTrue("the listener to close") { feature.listeningForwards().isEmpty() }
    }

    @Test
    fun aStopClosesTheForwardsOffTheHostsThread() {
        val forwards = GatedForwards()
        val feature = feature(forwards = forwards)
        harness.start(forwarding(freePort()).dialer, listOf(feature), capabilities = ON_PHONE)
        assertEquals("open", forwards.next())

        val host = harness.onHost { Thread.currentThread() }
        harness.stopGuest()
        assertEquals("close", forwards.next())
        assertNotSame(host, forwards.closedOn)
        harness.awaitTrue("the listener to close") { feature.listeningForwards().isEmpty() }
    }

    @Test
    fun aStopWaitsForAnApplyStillUnderWay() {
        val forwards = GatedForwards()
        forwards.holdOpens = CountDownLatch(1)
        val feature = feature(forwards = forwards)
        harness.start(forwarding(freePort()).dialer, listOf(feature), capabilities = ON_PHONE)
        assertTrue(forwards.opening.await(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS))

        // The apply is past its cancellation: it will run whatever the stop does.
        harness.stopGuest()
        assertNull("nothing closes before it ends", forwards.log.poll(NO_APPLY_MS, TimeUnit.MILLISECONDS))
        forwards.holdOpens.countDown()
        assertEquals(listOf("open", "close"), listOf(forwards.next(), forwards.next()))
        harness.awaitTrue("the listener to close") { feature.listeningForwards().isEmpty() }
    }

    @Test
    fun theNextAttachOpensOnlyOnceTheStopHasClosed() {
        val forwards = GatedForwards()
        val feature = feature(forwards = forwards)
        val port = freePort()
        harness.start(forwarding(port).dialer, listOf(feature), capabilities = ON_PHONE)
        assertEquals("open", forwards.next())

        forwards.holdCloses = CountDownLatch(1)
        harness.stopGuest()
        harness.running.value = true
        assertNull("nothing opens before the close", forwards.log.poll(NO_APPLY_MS, TimeUnit.MILLISECONDS))
        forwards.holdCloses.countDown()
        assertEquals(listOf("close", "open"), listOf(forwards.next(), forwards.next()))
        harness.awaitTrue("the next guest's listener") { feature.listeningForwards().any { it.hostPort == port } }
    }

    @Test
    fun aGuestListenerIsOfferedAndItsOfferWithdrawnWhenTheGuestStops() {
        val agent = FakeAgent { c ->
            when (c.hello.optString("stream")) {
                Wire.STREAM_CONTROL -> control(
                    c,
                    JSONObject().put("type", Wire.TYPE_CONFIG),
                    JSONObject().put("type", Wire.TYPE_PORT_LISTENERS).put("ports", JSONArray().put(8080))
                )
            }
        }.also { agents += it }
        val notices = Notices()
        val feature = feature(notices)
        harness.start(agent.dialer, listOf(feature), capabilities = ON_PHONE)
        assertEquals("post 8080", notices.next())
        assertEquals(ForwardOffers.State.OFFERED, feature.offers.value.offers[8080]?.state)

        harness.running.value = false
        assertEquals("cancel 8080", notices.next())
        assertTrue(feature.offers.value.offers.isEmpty())
    }

    @Test
    fun anAgentWithoutTheForwardFeatureGetsNoOffers() {
        val agent = FakeAgent(features = Protocol.FEATURES - Wire.FEATURE_FORWARD) { c ->
            when (c.hello.optString("stream")) {
                Wire.STREAM_CONTROL -> control(c, JSONObject().put("type", Wire.TYPE_PORT_LISTENERS).put("ports", JSONArray().put(8080)))
            }
        }.also { agents += it }
        val notices = Notices()
        val feature = feature(notices)
        val listeners = ListenersSeen()
        harness.start(agent.dialer, listOf(feature, listeners), capabilities = ON_PHONE)
        harness.awaitTrue("the attached feature's listeners") { listeners.seen }
        harness.onHost {}
        assertTrue(feature.offers.value.offers.isEmpty())
        assertTrue(notices.log.isEmpty())
    }

    private companion object {
        // An apply stays on this machine: one wrongly started shows well within this.
        const val NO_APPLY_MS = 500L
    }
}
