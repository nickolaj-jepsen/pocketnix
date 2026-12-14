package dev.nickolaj.pocketnix.agent

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer

/** PTY and FileOpen stream frames: [type u8][length u32 BE][payload]. */
object Frames {
    const val DATA = Wire.FRAME_DATA
    const val RESIZE = Wire.FRAME_RESIZE
    const val EXIT = Wire.FRAME_EXIT
    const val CLOSE = Wire.FRAME_CLOSE

    // FileOpen streams.
    const val FILE_READ = Wire.FILE_FRAME_READ
    const val FILE_WRITE = Wire.FILE_FRAME_WRITE
    const val FILE_SYNC = Wire.FILE_FRAME_SYNC
    const val FILE_COMMIT = Wire.FILE_FRAME_COMMIT
    const val FILE_OK = Wire.FILE_FRAME_OK
    const val FILE_ERROR = Wire.FILE_FRAME_ERROR
    const val MAX_PAYLOAD = Wire.MAX_FRAME_PAYLOAD

    class Frame(val type: Int, val payload: ByteArray)

    /** Encodes one frame; write it with a single write so frames don't interleave. */
    fun encode(type: Int, payload: ByteArray, offset: Int = 0, count: Int = payload.size): ByteArray {
        require(count <= MAX_PAYLOAD) { "frame payload $count bytes" }
        return ByteBuffer.allocate(5 + count).put(type.toByte()).putInt(count).put(payload, offset, count).array()
    }

    fun write(out: OutputStream, type: Int, payload: ByteArray, offset: Int = 0, count: Int = payload.size) {
        out.write(encode(type, payload, offset, count))
        out.flush()
    }

    /** Reads one frame, or null at a clean end of stream. */
    fun read(input: InputStream): Frame? {
        val type = input.read()
        if (type < 0) return null
        val header = ByteArray(4)
        readFully(input, header)
        val n = ByteBuffer.wrap(header).int
        if (n < 0 || n > MAX_PAYLOAD) throw IOException("frame length $n")
        val payload = ByteArray(n)
        readFully(input, payload)
        return Frame(type, payload)
    }

    internal fun readFully(input: InputStream, b: ByteArray, count: Int = b.size) {
        var off = 0
        while (off < count) {
            val r = input.read(b, off, count - off)
            if (r < 0) throw IOException("stream ended inside a frame", EOFException())
            off += r
        }
    }

    fun resize(rows: Int, cols: Int, xPixels: Int = 0, yPixels: Int = 0): ByteArray = ByteBuffer.allocate(8)
        .putShort(rows.coerceIn(0, 0xffff).toShort())
        .putShort(cols.coerceIn(0, 0xffff).toShort())
        .putShort(xPixels.coerceIn(0, 0xffff).toShort())
        .putShort(yPixels.coerceIn(0, 0xffff).toShort())
        .array()

    /** The exit status in an EXIT payload: the code, or minus the signal. */
    fun exitStatus(payload: ByteArray): Int {
        if (payload.size != 4) throw IOException("exit payload ${payload.size} bytes")
        return ByteBuffer.wrap(payload).int
    }
}

/**
 * UDP stream datagrams: [length u16 BE][payload], both ways, after the Hello.
 * Length 0 is a datagram. go/internal/protocol's WriteDatagram is the other side.
 */
object Datagrams {
    const val MAX_PAYLOAD = Wire.MAX_DATAGRAM
    private const val HEADER = 2

    /** One datagram's bytes, for a single write, so concurrent writers can't interleave. */
    fun encode(payload: ByteArray, offset: Int = 0, count: Int = payload.size - offset): ByteArray {
        require(count in 0..MAX_PAYLOAD) { "datagram of $count bytes" }
        val out = ByteArray(HEADER + count)
        out[0] = (count ushr 8).toByte()
        out[1] = count.toByte()
        System.arraycopy(payload, offset, out, HEADER, count)
        return out
    }

    /**
     * Reads the next datagram's length, or -1 at a clean end of stream.
     *
     * @throws IOException when the stream ends inside the length, or it says more than [MAX_PAYLOAD]
     */
    fun readLength(input: InputStream): Int {
        val high = input.read()
        if (high < 0) return -1
        val low = input.read()
        if (low < 0) throw IOException("stream ended inside a datagram's length", EOFException())
        val n = (high shl 8) or low
        if (n > MAX_PAYLOAD) throw IOException("datagram of $n bytes")
        return n
    }

    /**
     * Reads one datagram into [buffer]: its length, or -1 at a clean end of stream.
     *
     * @throws IOException when the stream ends inside it, or it doesn't fit [buffer] or [MAX_PAYLOAD]
     */
    fun read(input: InputStream, buffer: ByteArray): Int {
        val n = readLength(input)
        if (n < 0) return -1
        if (n > buffer.size) throw IOException("datagram of $n bytes for a buffer of ${buffer.size}")
        readPayload(input, buffer, n)
        return n
    }

    /**
     * Reads a datagram's [count] bytes, whose length [readLength] gave, into [buffer].
     *
     * @throws IOException when the stream ends first
     */
    fun readPayload(input: InputStream, buffer: ByteArray, count: Int) = Frames.readFully(input, buffer, count)
}
