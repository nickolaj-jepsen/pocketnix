package dev.nickolaj.pocketnix.gui

import dev.nickolaj.pocketnix.agent.Frames
import io.airlift.compress.zstd.ZstdCompressor
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import org.json.JSONObject

/** Compositor → app frames, written the way docs/gui-protocol.md specifies them. */
class CompositorFrames {
    val out = ByteArrayOutputStream()
    private var seq = 0

    fun bytes(): ByteArray = out.toByteArray()

    fun json(o: JSONObject) = apply { out.write(Frames.encode(GuiWire.JSON, o.toString().toByteArray())) }

    fun raw(type: Int, payload: ByteArray) = apply { out.write(Frames.encode(type, payload)) }

    fun hello(instance: String = "inst-1") = json(JSONObject().put("type", "hello").put("version", 2).put("compositor", "test").put("instance", instance))

    /** A window, or with [parent] a dialog drawn in [window]. */
    fun toplevel(id: Int, title: String = "", window: Int = id, parent: Int = 0, app: String = "", launch: String = "", tab: String = "", width: Int = 0, height: Int = 0) = json(
        JSONObject().put("type", "toplevel").put("id", id).put("window", window).put("parent", parent).put("title", title)
            .put("appId", "test").put("app", app).put("launch", launch).put("tab", tab)
            .put("width", width).put("height", height).put("decoration", "client")
    )

    fun surface(id: Int, window: Int, role: String = "toplevel", parent: Int = 0, toplevel: Int = if (role == "toplevel") id else window) = json(
        JSONObject().put("type", "surface").put("id", id).put("window", window).put("toplevel", toplevel).put("role", role).put("parent", parent)
    )

    fun ready() = json(JSONObject().put("type", "ready"))

    /**
     * One COMMIT and its COMMIT_DATA frames. [pixels] are the packed rect
     * rows; [split] is the most data bytes per frame, to exercise
     * COMMIT_DATA.
     */
    fun commit(
        surface: Int,
        window: Int,
        width: Int,
        height: Int,
        rects: List<IntArray>,
        pixels: ByteArray,
        flags: Int = GuiWire.FLAG_BUFFER,
        zstd: Boolean = false,
        scroll: Int = 0,
        hash: Long? = null,
        x: Int = 0,
        y: Int = 0,
        z: Int = 0,
        split: Int = Frames.MAX_PAYLOAD - 4,
        seq: Int = ++this.seq,
        headerSize: Int = GuiWire.COMMIT_HEADER_SIZE,
        /** The data as sent, when it isn't [pixels] compressed in one go. */
        encoded: ByteArray? = null,
        encoding: Int = if (zstd) GuiWire.ENCODING_ZSTD else GuiWire.ENCODING_RAW,
        format: Int = GuiWire.FORMAT_RGBA8888
    ) = apply {
        val data = encoded ?: if (zstd) compress(pixels) else pixels
        val f = flags or (if (hash != null) GuiWire.FLAG_HASH else 0)
        val head = ByteBuffer.allocate(headerSize + 16 * rects.size)
            .putShort(headerSize.toShort()).putShort(f.toShort()).putInt(surface).putInt(window).putInt(seq)
            .putShort(z.toShort()).put(format.toByte()).put(encoding.toByte()).put(0).put(0).putShort(0)
            .putInt(x).putInt(y).putInt(width).putInt(height).putInt(width).putInt(height)
            .putInt(0).putInt(0).putInt(width).putInt(height)
            .putInt(scroll).putInt(rects.size).putInt(data.size).putInt(0).putLong(hash ?: 0)
        head.position(headerSize)
        for (r in rects) for (v in r) head.putInt(v)
        val first = minOf(data.size, Frames.MAX_PAYLOAD - head.capacity(), split)
        out.write(Frames.encode(GuiWire.COMMIT, head.array() + data.copyOfRange(0, first)))
        var off = first
        while (off < data.size) {
            val n = minOf(split, data.size - off)
            out.write(Frames.encode(GuiWire.COMMIT_DATA, ByteBuffer.allocate(4 + n).putInt(seq).put(data, off, n).array()))
            off += n
        }
    }

    /** A VIDEO commit of [unit], an H.264 access unit: a keyframe when [full]. */
    fun video(surface: Int, window: Int, width: Int, height: Int, unit: ByteArray, full: Boolean) = commit(
        surface, window, width, height, listOf(intArrayOf(0, 0, width, height)), ByteArray(0),
        GuiWire.FLAG_BUFFER or (if (full) GuiWire.FLAG_FULL else 0), encoded = unit, encoding = GuiWire.ENCODING_VIDEO, format = GuiWire.FORMAT_RGBX8888
    )

    /** A FULL commit of [content] (width × height × 4 bytes). */
    fun full(surface: Int, window: Int, width: Int, height: Int, content: ByteArray, extra: Int = 0, zstd: Boolean = false) = commit(surface, window, width, height, listOf(intArrayOf(0, 0, width, height)), content, GuiWire.FLAG_BUFFER or GuiWire.FLAG_FULL or extra, zstd)

    companion object {
        fun compress(b: ByteArray): ByteArray {
            val c = ZstdCompressor()
            val out = ByteArray(c.maxCompressedLength(b.size))
            val n = c.compress(b, 0, b.size, out, 0, out.size)
            return out.copyOf(n)
        }
    }
}

/** A PAGES commit's data: the page count, then each page's address. */
fun pageList(vararg addresses: Long): ByteArray = ByteBuffer.allocate(4 + 8 * addresses.size).putInt(addresses.size).apply { addresses.forEach { putLong(it) } }.array()

/** Guest RAM as an array from guest-physical [base], for PAGES commits without the native mapping. */
class ArrayGuestRam(val base: Long, val ram: ByteArray) : Unpacker by JavaUnpacker {
    override fun guestPages(src: ByteArray, dst: ByteArray, len: Int) {
        val b = ByteBuffer.wrap(src)
        val pages = b.int
        if (src.size != 4 + 8 * pages || pages != (len + GuiWire.GUEST_PAGE - 1) / GuiWire.GUEST_PAGE) throw GuiProtocolException("page list")
        for (i in 0 until pages) {
            val at = (b.long - base).toInt()
            System.arraycopy(ram, at, dst, i * GuiWire.GUEST_PAGE, minOf(GuiWire.GUEST_PAGE, len - i * GuiWire.GUEST_PAGE))
        }
    }
}

/** aircompressor's pure-Java zstd, standing in for the app's native one. */
object JavaUnpacker : Unpacker {
    override fun unpack(src: ByteArray, dst: ByteArray, dstOff: Int, dstLen: Int) {
        val n = io.airlift.compress.zstd.ZstdDecompressor().decompress(src, 0, src.size, dst, dstOff, dstLen)
        if (n != dstLen) throw GuiProtocolException("zstd data decompressed to $n bytes, not $dstLen")
    }
}
