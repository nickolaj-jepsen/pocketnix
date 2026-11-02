package dev.nickolaj.pocketnix.forward

import dev.nickolaj.pocketnix.agent.FakeAgent
import dev.nickolaj.pocketnix.agent.FakeConn
import dev.nickolaj.pocketnix.agent.Protocol
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.Feature
import dev.nickolaj.pocketnix.core.FeatureHarness
import dev.nickolaj.pocketnix.core.FeatureHost
import java.io.DataInputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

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
        override fun post(offer: ForwardOffers.Offer, phonePort: Int?, lan: Boolean, hostname: String?) = log.put("post ${offer.port}")
        override fun cancel(port: Int) = log.put("cancel $port")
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

    private fun feature(notices: OfferNotices = Notices()) = ForwardFeature(PortForwards("test"), notices, harness.scope)

    /** A control stream that pushes [pushes], then answers nothing. */
    private fun control(c: FakeConn, vararg pushes: JSONObject) {
        pushes.forEach(c::send)
        while (c.readJson() != null) Unit
    }

    @Test
    fun aModuleForwardRelaysToTheGuestUntilTheGuestStops() {
        val phonePort = ServerSocket(0).use { it.localPort }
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
        harness.start(agent.dialer, listOf(feature))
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
        harness.start(agent.dialer, listOf(feature))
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
        harness.start(agent.dialer, listOf(feature, listeners))
        harness.awaitTrue("the attached feature's listeners") { listeners.seen }
        harness.onHost {}
        assertTrue(feature.offers.value.offers.isEmpty())
        assertTrue(notices.log.isEmpty())
    }
}
