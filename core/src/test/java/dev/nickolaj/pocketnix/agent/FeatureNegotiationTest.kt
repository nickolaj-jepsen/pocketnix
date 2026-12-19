package dev.nickolaj.pocketnix.agent

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Both Hellos' features maps: the app's reaches the agent, the agent's reaches
 * [ControlChannel.Link.Up], and what an agent lacks stays out of its config.
 * A legacy agent, which sends no map, serves protocol 1's features.
 */
class FeatureNegotiationTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val closing = mutableListOf<AutoCloseable>()

    @After
    fun tearDown() {
        scope.cancel()
        closing.forEach { it.close() }
    }

    private fun <T : AutoCloseable> T.closed() = also { closing += it }

    /** A config with every section a feature can hide. */
    private val config = JSONObject(
        """{"type":"config","hostname":"fake","audio":true,"gui":{"enable":true},"forwards":[{"name":"web","guestPort":8080}],
        "jobs":[{"name":"backup","conditions":["charging"],"intervalSeconds":86400,"limitSeconds":3600}]}"""
    )

    /** A fake agent sending [features] (null: none) that pushes [config], and the app's Hellos it got. */
    private fun fake(features: Map<String, Int>?): Pair<FakeAgent, LinkedBlockingQueue<JSONObject>> {
        val hellos = LinkedBlockingQueue<JSONObject>()
        val a = FakeAgent(features = features) { c ->
            hellos += c.hello
            c.send(config)
            while (c.readJson() != null) Unit
        }.closed()
        return a to hellos
    }

    private fun control(dialer: AgentDialer): Pair<ControlChannel.Link.Up, GuestConfig> = runBlocking {
        val ch = ControlChannel(scope, "test").also { it.start(dialer) }
        withTimeout(10_000) { ch.link.filterIsInstance<ControlChannel.Link.Up>().first() to ch.config.filterNotNull().first() }
    }

    @Test
    fun theRealAgentSendsItsMapToAnAppWithOrWithoutOne() {
        val agent = RealAgent("""{"shell":"/bin/sh","gui":{"enable":true},"forwards":[{"name":"web","guestPort":8080}]}""").closed()

        val (s, legacyAppReply) = agent.dialer.open(Protocol.hello(Wire.STREAM_CONTROL, "test").apply { remove("features") })
        s.close()
        assertEquals(2, Protocol.features(legacyAppReply)?.get("terminal"))

        val (up, cfg) = control(agent.dialer)
        assertEquals(2, up.features?.get("terminal"))
        assertEquals(1, up.features?.get("hostfs"))
        assertTrue(up.serves("gui"))
        assertFalse(up.serves("teleport"))
        assertNotNull(cfg.gui)
        assertEquals("web", cfg.forwards.single().name)
    }

    @Test
    fun theAppsHelloCarriesItsMap() {
        val (a, hellos) = fake(Protocol.FEATURES)
        control(a.dialer)
        val hello = hellos.poll(5, TimeUnit.SECONDS)
        assertNotNull("the fake got no Hello", hello)
        val features = Protocol.features(hello!!)
        assertEquals(2, features?.get("terminal"))
        assertEquals(1, features?.get("gui"))
    }

    @Test
    fun theAppsHelloNamesWhatItSpeaks() {
        val (a, hellos) = fake(Protocol.FEATURES)
        val (_, cfg) = control(a.dialer)
        assertEquals("what it speaks is there", "backup", cfg.jobs.single().name)
        val features = Protocol.features(hellos.poll(5, TimeUnit.SECONDS)!!)!!
        for (name in listOf("control", "managed", "host", "notify", "clipboard", "jobs")) {
            assertTrue("no $name in $features", name in features)
        }
    }

    @Test
    fun aLegacyAgentServesProtocolOnesFeatures() {
        val (a, _) = fake(null)
        val (up, cfg) = control(a.dialer)
        assertNull(up.features)
        assertTrue(up.serves("gui"))
        assertTrue(up.serves("hostfs"))
        assertTrue(up.serves("managed"))
        assertTrue(up.serves("clipboard"))
        assertFalse(up.serves("gui", version = 2))
        assertFalse(up.serves("teleport"))
        assertNotNull(cfg.gui)
        assertTrue(cfg.audio)
        assertTrue("it can't run any", cfg.jobs.isEmpty())
        assertEquals("web", cfg.forwards.single().name)
    }

    @Test
    fun whatTheAgentLacksIsHidden() {
        val (a, _) = fake(mapOf("terminal" to 1, "files" to 1))
        val (up, cfg) = control(a.dialer)
        assertFalse(up.serves("gui"))
        assertNull(cfg.gui)
        assertFalse(cfg.audio)
        assertTrue(cfg.forwards.isEmpty())
        assertTrue(cfg.jobs.isEmpty())
        assertEquals("fake", cfg.hostname)
    }
}
