package dev.nickolaj.pocketnix.audio

import dev.nickolaj.pocketnix.KnobRegistry
import dev.nickolaj.pocketnix.agent.FakeAgent
import dev.nickolaj.pocketnix.agent.FakeConn
import dev.nickolaj.pocketnix.agent.Protocol
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.FeatureHarness
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** [AudioFeature] plays the agent's audio stream while attached. */
class AudioFeatureTest {
    private val harness = FeatureHarness()
    private val agents = mutableListOf<FakeAgent>()

    @After
    fun tearDown() {
        harness.close()
        agents.forEach { it.close() }
    }

    /** Keeps what it is given to play. */
    private class Recording : AudioOutput {
        private val played = ByteArrayOutputStream()
        val closed = CountDownLatch(1)

        fun played(): ByteArray = synchronized(played) { played.toByteArray() }

        override fun write(pcm: ByteArray, len: Int) = synchronized(played) { played.write(pcm, 0, len) }

        override fun close() = closed.countDown()
    }

    /** A control stream that pushes a config turning sound on, then answers nothing. */
    private fun soundOn(c: FakeConn) {
        c.send(JSONObject().put("type", Wire.TYPE_CONFIG).put("audio", true))
        while (c.readJson() != null) Unit
    }

    @Test
    fun framesPlayWhileAttachedAndDetachingEndsTheStream() {
        // Three frames, the second cut across two writes.
        val pcm = ByteArray(12) { it.toByte() }
        val ended = CountDownLatch(1)
        val agent = FakeAgent { c ->
            when (c.hello.optString("stream")) {
                Wire.STREAM_CONTROL -> soundOn(c)

                Wire.STREAM_AUDIO -> {
                    c.output.write(pcm, 0, 6)
                    c.output.flush()
                    c.output.write(pcm, 6, 6)
                    c.output.flush()
                    if (c.input.read() < 0) ended.countDown()
                }
            }
        }.also { agents += it }
        val output = Recording()
        val feature = AudioFeature(GuestAudio("test") { output }, KnobRegistry.audio)
        harness.start(agent.dialer, listOf(feature))

        harness.awaitTrue("the frames to play") { output.played().size == pcm.size }
        assertArrayEquals(pcm, output.played())
        assertEquals(GuestAudio.Status.STREAMING, feature.status)

        harness.running.value = false
        assertTrue("the audio stream ended", ended.await(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS))
        assertTrue("the output closed", output.closed.await(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS))
        assertEquals(GuestAudio.Status.OFF, feature.status)
    }

    @Test
    fun anAgentWithoutTheAudioFeatureIsNotAskedForSound() {
        val agent = FakeAgent(features = Protocol.FEATURES - Wire.FEATURE_AUDIO) { c ->
            when (c.hello.optString("stream")) {
                Wire.STREAM_CONTROL -> soundOn(c)
                else -> error("dialed ${c.hello}")
            }
        }.also { agents += it }
        val feature = AudioFeature(GuestAudio("test") { Recording() }, KnobRegistry.audio)
        harness.start(agent.dialer, listOf(feature))
        harness.awaitTrue("the config") { harness.control.config.value != null }
        // The config's collectors have seen it once the host's thread is past it.
        harness.onHost {}
        assertEquals(GuestAudio.Status.OFF, feature.status)
        assertEquals(1, agent.connections.get())
    }
}
