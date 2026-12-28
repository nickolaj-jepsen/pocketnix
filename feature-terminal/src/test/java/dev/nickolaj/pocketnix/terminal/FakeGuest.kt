package dev.nickolaj.pocketnix.terminal

import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.agent.FakeAgent
import dev.nickolaj.pocketnix.agent.FakeConn
import dev.nickolaj.pocketnix.agent.Frames
import dev.nickolaj.pocketnix.agent.Protocol
import dev.nickolaj.pocketnix.agent.Refusal
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.FeatureHarness
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONArray
import org.json.JSONObject

/**
 * A guest whose control stream pushes [config] and stays until [dropControl]
 * ends it, whose pty streams are recorded in [ptys] and write [output], and
 * whose font stream sends [font].
 */
internal class FakeGuest(
    private val config: JSONObject = JSONObject().put("type", Wire.TYPE_CONFIG),
    private val output: String = "",
    private val font: ByteArray = ByteArray(0),
    features: Map<String, Int>? = Protocol.FEATURES,
    refuse: (JSONObject) -> Refusal? = { null },
    /** The ids its new sessions get, in order; the last repeats. */
    private val tabIds: List<String> = listOf("agent-tab")
) : Closeable {
    private val opened = AtomicInteger()

    /** The session id every pty stream is answered with, whatever it asked for; null for the one asked for, or a new one. */
    @Volatile var answerWith: String? = null

    /** The tab ids its sessions request lists as live. */
    @Volatile var live: List<String> = emptyList()

    /** Those of [live] that it says are idle. */
    @Volatile var idle: Set<String> = emptySet()

    /** The sessions request's whole answer, instead of [live]'s. */
    @Volatile var listing: JSONArray? = null

    /** Holds the answers to its sessions requests, made up when they came, until it's down. */
    @Volatile var holdList: CountDownLatch? = null

    /** Whether its sessions request is refused. */
    @Volatile var listFails = false

    /** How often it was asked for its sessions. */
    val listed = AtomicInteger()
    val ptys = LinkedBlockingQueue<JSONObject>()

    /** The tab ids of the sessions a stream told to close. */
    val closes = LinkedBlockingQueue<String>()
    val typed = ByteArrayOutputStream()

    @Volatile private var drop = CountDownLatch(1)

    val agent = FakeAgent(
        refuse = refuse,
        features = features,
        answer = { hello ->
            when (hello.optString("stream")) {
                // From where it's asked to go on: this one dropped nothing.
                Wire.STREAM_PTY -> mapOf("tab" to (answerWith ?: hello.optString("tab")).ifEmpty { tabIds[minOf(opened.getAndIncrement(), tabIds.lastIndex)] }, "offset" to hello.optLong("offset"))

                Wire.STREAM_FONT -> mapOf("size" to font.size)

                else -> emptyMap()
            }
        }
    ) { c -> serve(c) }

    val dialer: AgentDialer get() = agent.dialer

    private fun serve(c: FakeConn) {
        when (c.hello.optString("stream")) {
            Wire.STREAM_CONTROL -> {
                c.send(config)
                Thread {
                    while (true) {
                        val req = c.readJson() ?: break
                        if (req.optString("type") == Wire.TYPE_PING) c.send(JSONObject().put("type", Wire.TYPE_PONG).put("id", req.getInt("id")))
                        if (req.optString("type") != Wire.TYPE_SESSIONS) continue
                        listed.incrementAndGet()
                        if (listFails) {
                            c.send(JSONObject().put("type", Wire.TYPE_ERROR).put("id", req.getInt("id")).put("code", Wire.CODE_BUSY).put("message", "busy"))
                            continue
                        }
                        val sessions = listing ?: JSONArray(live.map { JSONObject().put("tab", it).put("profile", "shell").put("end", 0).apply { if (it in idle) put("idle", true) } })
                        holdList?.await()
                        c.send(JSONObject().put("type", Wire.TYPE_SESSIONS).put("id", req.getInt("id")).put("sessions", sessions))
                    }
                }.apply { isDaemon = true }.start()
                drop.await()
            }

            Wire.STREAM_PTY -> {
                ptys.put(c.hello)
                if (output.isNotEmpty()) Frames.write(c.output, Frames.DATA, output.toByteArray())
                while (true) {
                    val f = Frames.read(c.input) ?: break
                    if (f.type == Frames.DATA) synchronized(typed) { typed.write(f.payload) }
                    if (f.type == Frames.DATA && String(f.payload) == EXIT) {
                        Frames.write(c.output, Frames.EXIT, ByteArray(4))
                        break
                    }
                    if (f.type == Frames.CLOSE) {
                        // A close ends the session, so a later list leaves it out.
                        live -= answerWith ?: c.hello.optString("tab")
                        closes.put(answerWith ?: c.hello.optString("tab"))
                        break
                    }
                }
            }

            Wire.STREAM_FONT -> {
                c.output.write(font)
                c.output.flush()
            }
        }
    }

    /** Ends the control stream, as an agent restart does; the channel dials again. */
    fun dropControl() {
        val old = drop
        drop = CountDownLatch(1)
        old.countDown()
    }

    fun typed(): String = synchronized(typed) { typed.toString(Charsets.UTF_8.name()) }

    fun nextPty(): JSONObject = checkNotNull(ptys.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS)) { "no pty stream" }

    override fun close() = agent.close()

    companion object {
        /** Typed at once, it ends the session's program. */
        const val EXIT = "exit\r"
    }
}
