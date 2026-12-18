package dev.nickolaj.pocketnix.agent

import android.os.ParcelFileDescriptor
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.FilterInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import org.json.JSONObject

/**
 * One connection to the agent. [close] must wake a thread blocked reading [input],
 * and do no I/O of its own: the app calls it on the main thread, where Android forbids
 * network I/O, and its other end may be stuck.
 */
interface AgentStream : Closeable {
    val input: InputStream
    val output: OutputStream

    /** Signals end of input to the agent, keeping [input] readable. */
    fun shutdownOutput()

    /**
     * Gives up the connection's descriptor, for another process to carry on
     * with, or null where there's none to give. The connection stays open; this
     * stream is closed. Only for one freshly dialled: what [input] has read
     * ahead is lost.
     *
     * @throws java.io.IOException when it can't, with the stream as it was
     */
    fun handOver(): ParcelFileDescriptor? = null
}

/** Opens connections to the agent: vsock on the phone, an SSH channel to a remote, or TCP to a desktop agent in debug builds. */
fun interface AgentDialer {
    fun dial(): AgentStream
}

/**
 * Dials and exchanges Hellos; returns the stream ready for its own traffic and
 * the agent's Hello. Its input is buffered from the first byte, so reading
 * lines and frames costs no syscall per byte.
 */
fun AgentDialer.open(hello: JSONObject): Pair<AgentStream, JSONObject> {
    val s = BufferedStream(dial())
    try {
        Protocol.writeJson(s.output, hello)
        return s to Protocol.readHello(s.input)
    } catch (e: Throwable) {
        s.close()
        throw e
    }
}

private class BufferedStream(s: AgentStream) : AgentStream by s {
    // BufferedInputStream asks available() after a short read, and an app may not FIONREAD a vsock fd.
    override val input: InputStream = BufferedInputStream(
        object : FilterInputStream(s.input) {
            override fun available() = 0
        },
        64 * 1024
    )
}

class TcpDialer(private val host: String, private val port: Int) : AgentDialer {
    override fun dial(): AgentStream {
        val sock = Socket()
        sock.connect(InetSocketAddress(host, port), 5_000)
        sock.tcpNoDelay = true
        return SocketStream(sock)
    }
}

class SocketStream(private val sock: Socket) : AgentStream {
    override val input: InputStream = sock.getInputStream()
    override val output: OutputStream = sock.getOutputStream()
    override fun shutdownOutput() = runCatching { sock.shutdownOutput() }.let {}
    override fun close() = sock.close()
}
