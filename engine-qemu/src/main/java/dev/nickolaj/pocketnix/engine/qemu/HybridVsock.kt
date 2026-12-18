package dev.nickolaj.pocketnix.engine.qemu

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.ParcelFileDescriptor
import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.agent.AgentStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Asks vhost-device-vsock, on a new connection to its host socket, for guest
 * [port]. It reads a byte at a time: whatever follows the answer is the caller's.
 *
 * @throws IOException until the guest's agent listens: vhost-device-vsock then
 *   closes the connection or doesn't answer `OK`
 */
internal fun connectToGuestPort(input: InputStream, output: OutputStream, port: Int) {
    output.write("CONNECT $port\n".toByteArray())
    output.flush()
    val line = StringBuilder()
    while (true) {
        val b = input.read()
        if (b < 0) throw IOException("vhost-device-vsock closed the connection")
        if (b == '\n'.code) break
        line.append(b.toChar())
        if (line.length > MAX_ANSWER) throw IOException("no answer from vhost-device-vsock: $line")
    }
    if (!line.startsWith("OK ")) throw IOException("vhost-device-vsock answered: $line")
}

private const val MAX_ANSWER = 64

/** The agent on guest [port], through vhost-device-vsock's socket at [path]; [answered] after each connection. */
internal class HybridVsockDialer(private val path: String, private val port: Int, private val answered: () -> Unit) : AgentDialer {
    override fun dial(): AgentStream {
        val socket = LocalSocket()
        try {
            socket.connect(LocalSocketAddress(path, LocalSocketAddress.Namespace.FILESYSTEM))
            socket.soTimeout = ANSWER_TIMEOUT_MS
            connectToGuestPort(socket.inputStream, socket.outputStream, port)
            socket.soTimeout = 0
        } catch (e: IOException) {
            runCatching { socket.close() }
            throw e
        }
        answered()
        return LocalSocketStream(socket)
    }

    private companion object {
        const val ANSWER_TIMEOUT_MS = 10_000
    }
}

/** A connected unix socket; shutdown wakes threads blocked reading it, as close alone doesn't. */
private class LocalSocketStream(private val socket: LocalSocket) : AgentStream {
    override val input: InputStream = socket.inputStream
    override val output: OutputStream = socket.outputStream

    override fun shutdownOutput() {
        runCatching { socket.shutdownOutput() }
    }

    override fun handOver(): ParcelFileDescriptor? {
        val given = ParcelFileDescriptor.dup(socket.fileDescriptor ?: return null)
        // Not [close], whose shutdowns would end the connection for the other descriptor too.
        socket.close()
        return given
    }

    override fun close() {
        runCatching { socket.shutdownInput() }
        runCatching { socket.shutdownOutput() }
        socket.close()
    }
}
