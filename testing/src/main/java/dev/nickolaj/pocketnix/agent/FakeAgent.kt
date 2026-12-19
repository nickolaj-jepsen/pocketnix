package dev.nickolaj.pocketnix.agent

import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject

/** One accepted connection after its Hello: the app's Hello, and the raw streams. */
class FakeConn(val hello: JSONObject, val input: InputStream, val output: OutputStream, private val codes: Boolean = true) {
    fun send(line: String) {
        output.write((line + "\n").toByteArray())
        output.flush()
    }

    fun send(msg: JSONObject) = send(msg.toString())

    fun readJson(): JSONObject? = runCatching { JSONObject(Protocol.readLine(input)) }.getOrNull()

    /** Sends an error answering request [id] (null: none) as the agent does, its [code] left out by an agent without codes. */
    fun sendError(message: String, code: String, id: Int? = null) = send(errorJson(message, code, codes).apply { id?.let { put("id", it) } })
}

/** An agent's error message; [codes] false is an older agent's, which has only the text. */
fun errorJson(message: String, code: String, codes: Boolean = true): JSONObject = JSONObject().put("type", Wire.TYPE_ERROR).put("message", message).apply { if (codes) put("code", code) }

/** A Hello the fake refuses, with the agent's [message] and [code]. */
data class Refusal(val message: String, val code: String)

/**
 * A TCP stand-in for the agent: answers every Hello that [refuse] lets
 * through, then hands the connection to [serve]. [codes] false makes its
 * errors an older agent's, without codes; [features] is the map its Hellos
 * carry, null for a legacy agent's Hellos without one; [answer] adds a
 * stream's own fields to its Hello (a file stream's `file`).
 */
class FakeAgent(
    private val codes: Boolean = true,
    private val refuse: (hello: JSONObject) -> Refusal? = { null },
    private val features: Map<String, Int>? = Protocol.FEATURES,
    private val answer: (hello: JSONObject) -> Map<String, Any> = { emptyMap() },
    /** Where it listens: a port a test dialed before there was an agent, or any. */
    onPort: Int = 0,
    private val serve: (FakeConn) -> Unit
) : Closeable {
    private val server = ServerSocket(onPort)
    val connections = AtomicInteger()
    val port: Int get() = server.localPort
    val dialer = TcpDialer("127.0.0.1", server.localPort)

    init {
        Thread {
            while (true) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                connections.incrementAndGet()
                Thread {
                    sock.use {
                        runCatching {
                            val input = sock.getInputStream()
                            val hello = JSONObject(Protocol.readLine(input))
                            val refusal = refuse(hello)
                            if (refusal != null) {
                                Protocol.writeJson(sock.getOutputStream(), errorJson(refusal.message, refusal.code, codes))
                                return@runCatching
                            }
                            val reply = JSONObject().put("type", "hello").put("version", 1).put("agent", "fake")
                            features?.let { reply.put("features", JSONObject(it)) }
                            for ((k, v) in answer(hello)) reply.put(k, v)
                            Protocol.writeJson(sock.getOutputStream(), reply)
                            serve(FakeConn(hello, input, sock.getOutputStream(), codes))
                        }
                    }
                }.apply { isDaemon = true }.start()
            }
        }.apply { isDaemon = true }.start()
    }

    override fun close() = server.close()
}
