package dev.nickolaj.pocketnix.engine.avf

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import dev.nickolaj.pocketnix.agent.AgentStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * What [VsockStream] asks of a descriptor. A wake-up that doesn't depend on socket shutdown, as sepolicy may deny the app
 * that on these descriptors (`core/AGENTS.md`) and closing a Linux socket's descriptor doesn't reliably wake a read.
 */
internal interface StreamDescriptor {
    /** Waits for input: true when there's some or the far end went, false once [wake] has been called. */
    fun awaitReadable(): Boolean

    fun read(buffer: ByteArray, offset: Int, count: Int): Int

    fun write(buffer: ByteArray, offset: Int, count: Int): Int

    /** Half-closes the way out, or does nothing where it's denied. */
    fun shutdownOutput()

    /** Ends [awaitReadable] for good. The way out stays as it is. */
    fun wakeReader()

    /** Tries a socket shutdown both ways, which ends a blocked write where it's allowed. */
    fun shutdown()

    /** Closes the descriptor. Called once, with no call in progress. */
    fun close()

    /** In place of [close]: the descriptor, as open and connected as it was. */
    fun give(): ParcelFileDescriptor
}

/**
 * An agent's connected stream. Closing wakes a blocked read at once; `available()` answers 0 rather than asking the
 * kernel, which throws here; each way out holds the descriptor until the last is closed, so closing one doesn't break the
 * other, and it's released exactly once.
 */
internal class VsockStream(private val descriptor: StreamDescriptor) : AgentStream {
    private val lock = Any()
    private var inputOpen = true
    private var outputOpen = true
    private var callsInProgress = 0
    private var released = false

    override val input: InputStream = object : InputStream() {
        private val single = ByteArray(1)

        override fun read(): Int = if (read(single, 0, 1) < 0) -1 else single[0].toInt() and 0xff

        override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
            if (count == 0) return 0
            if (!enter { inputOpen }) return -1
            try {
                while (true) {
                    if (!descriptor.awaitReadable()) return -1
                    if (!synchronized(lock) { inputOpen }) return -1
                    val n = try {
                        descriptor.read(buffer, offset, count)
                    } catch (e: ErrnoException) {
                        if (e.errno == OsConstants.EAGAIN) continue
                        throw IOException("vsock read: ${e.message}", e)
                    }
                    return if (n == 0) -1 else n
                }
            } finally {
                leave()
            }
        }

        override fun available(): Int = 0

        override fun close() = closeWay(input = true, output = false)
    }

    override val output: OutputStream = object : OutputStream() {
        override fun write(byte: Int) = write(byteArrayOf(byte.toByte()), 0, 1)

        override fun write(buffer: ByteArray, offset: Int, count: Int) {
            if (!enter { outputOpen }) throw IOException("the stream is closed")
            try {
                var at = offset
                val end = offset + count
                while (at < end) {
                    at += try {
                        descriptor.write(buffer, at, end - at)
                    } catch (e: ErrnoException) {
                        throw IOException("vsock write: ${e.message}", e)
                    }
                }
            } finally {
                leave()
            }
        }

        override fun close() = closeWay(input = false, output = true)
    }

    private inline fun enter(open: () -> Boolean): Boolean = synchronized(lock) {
        if (!open() || released) return false
        callsInProgress++
        true
    }

    private fun leave() {
        val release = synchronized(lock) {
            callsInProgress--
            mayRelease()
        }
        if (release) descriptor.close()
    }

    // Under the lock: true at most once.
    private fun mayRelease(): Boolean {
        if (inputOpen || outputOpen || released || callsInProgress > 0) return false
        released = true
        return true
    }

    override fun shutdownOutput() {
        val open = synchronized(lock) { outputOpen && !released }
        if (open) runCatching { descriptor.shutdownOutput() }
    }

    override fun handOver(): ParcelFileDescriptor? {
        synchronized(lock) {
            if (!inputOpen || !outputOpen || callsInProgress > 0) return null
            inputOpen = false
            outputOpen = false
            released = true
        }
        return descriptor.give()
    }

    override fun close() = closeWay(input = true, output = true)

    private fun closeWay(input: Boolean, output: Boolean) {
        val wakeReader: Boolean
        val bothClosed: Boolean
        val release: Boolean
        synchronized(lock) {
            wakeReader = input && inputOpen
            val hadOne = inputOpen || outputOpen
            if (input) inputOpen = false
            if (output) outputOpen = false
            bothClosed = hadOne && !inputOpen && !outputOpen
            release = mayRelease()
        }
        if (wakeReader) runCatching { descriptor.wakeReader() }
        if (bothClosed) runCatching { descriptor.shutdown() }
        if (release) descriptor.close()
    }
}

/**
 * An agent's stream over [socket], which it owns: one of AVF's, or one that another process dialled and handed over
 * ([AgentStream.handOver]), of any engine's.
 *
 * @throws IOException with [socket] closed
 */
fun descriptorStream(socket: ParcelFileDescriptor): AgentStream = try {
    VsockStream(SocketDescriptor(socket))
} catch (e: IOException) {
    runCatching { socket.close() }
    throw e
}

/** A connected vsock descriptor, which this owns. */
internal class SocketDescriptor(private val socket: ParcelFileDescriptor) : StreamDescriptor {
    private val wakePipe = ParcelFileDescriptor.createPipe()

    override fun awaitReadable(): Boolean {
        val mine = StructPollfd().apply {
            fd = socket.fileDescriptor
            events = OsConstants.POLLIN.toShort()
        }
        val waker = StructPollfd().apply {
            fd = wakePipe[0].fileDescriptor
            events = OsConstants.POLLIN.toShort()
        }
        while (true) {
            try {
                Os.poll(arrayOf(mine, waker), -1)
            } catch (e: ErrnoException) {
                if (e.errno == OsConstants.EINTR) continue
                throw IOException("vsock poll: ${e.message}", e)
            }
            if (waker.revents.toInt() != 0) return false
            if (mine.revents.toInt() != 0) return true
        }
    }

    override fun read(buffer: ByteArray, offset: Int, count: Int): Int = Os.read(socket.fileDescriptor, buffer, offset, count)

    override fun write(buffer: ByteArray, offset: Int, count: Int): Int = Os.write(socket.fileDescriptor, buffer, offset, count)

    override fun shutdownOutput() {
        try {
            Os.shutdown(socket.fileDescriptor, OsConstants.SHUT_WR)
        } catch (_: ErrnoException) {
            // sepolicy's answer here: half-closing does nothing, and the far end learns at the close.
        }
    }

    override fun wakeReader() {
        // Closing the write end is what poll sees, and it can't block.
        runCatching { wakePipe[1].close() }
    }

    override fun shutdown() {
        try {
            Os.shutdown(socket.fileDescriptor, OsConstants.SHUT_RDWR)
        } catch (_: ErrnoException) {
            // As above.
        }
    }

    override fun close() {
        closeWakePipe()
        runCatching { socket.close() }
    }

    override fun give(): ParcelFileDescriptor {
        closeWakePipe()
        return socket
    }

    private fun closeWakePipe() = wakePipe.reversed().forEach { runCatching { it.close() } }
}
