// The app's side of the GUI protocol; docs/gui-protocol.md is the contract.
package dev.nickolaj.pocketnix.gui

import dev.nickolaj.pocketnix.agent.Frames
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** A violation of the GUI protocol: the connection is closed, and the reconnect replays everything. */
class GuiProtocolException(message: String) : IOException(message)

object Gui {
    /**
     * [guestRam]: the app maps guest RAM ([dev.nickolaj.pocketnix.core.GuestRam]), so commits may be PAGES.
     * [videoSurfaces]: how many surfaces the app decodes as H.264 at once, 0 for none (gui-protocol.md, Video commits).
     */
    fun hello(app: String, hashes: Boolean, guestRam: Boolean = false, videoSurfaces: Int = 0): ByteArray = json(
        JSONObject().put("type", "hello").put("version", GuiWire.VERSION).put("minVersion", GuiWire.MIN_VERSION).put("app", app).put("hashes", hashes)
            .apply { if (guestRam) put("guestRam", true) }
            .apply {
                if (videoSurfaces > 0) put(GuiWire.HELLO_VIDEO_CODECS, JSONArray().put(GuiWire.CODEC_H264)).put(GuiWire.HELLO_VIDEO_SURFACES, videoSurfaces)
            }
    )

    /** [refreshMilliHz]: the display's refresh rate in mHz. */
    fun output(width: Int, height: Int, scale: Float, refreshMilliHz: Int): ByteArray = json(
        JSONObject().put("type", "output").put("width", width).put("height", height).put("scale", scale.toDouble()).put("refresh", refreshMilliHz)
    )

    fun window(state: WindowState): ByteArray = json(
        JSONObject()
            .put("type", "window")
            .put("id", state.id.toUInt().toLong())
            .put("width", state.width)
            .put("height", state.height)
            .put("scale", state.scale.toDouble())
            .put("focused", state.focused)
            .put("visible", state.visible)
            .put("maximized", state.maximized)
            .put("fullscreen", state.fullscreen)
    )

    /** New windows' size factors: [size] for any entry, [apps] by entry id for those that differ. */
    fun settings(size: Float, apps: Map<String, Float>): ByteArray {
        val o = JSONObject()
        for ((id, f) in apps) o.put(id, JSONObject().put("size", f.toDouble()))
        return json(JSONObject().put("type", "settings").put("size", size.toDouble()).put("apps", o))
    }

    /** The guest's XKB layout and variant; "" for the compositor's default. */
    fun keyboardLayout(layout: String, variant: String): ByteArray = json(JSONObject().put("type", "keyboard-layout").put("layout", layout).put("variant", variant))

    /** Types [text] into [window] as key presses. */
    fun text(window: Int, text: String): ByteArray = json(JSONObject().put("type", "text").put("window", window.toUInt().toLong()).put("text", text))

    /** One text-input-v3 `done` for text input [session]: lengths and the preedit cursor in UTF-8 bytes. */
    fun ime(session: Int, serial: Int, edit: ImeEdit): ByteArray = json(
        JSONObject()
            .put("type", "ime")
            .put("session", session)
            .put("serial", serial)
            .put("deleteBefore", edit.deleteBefore)
            .put("deleteAfter", edit.deleteAfter)
            .put("commit", edit.commit)
            .put("preedit", edit.preedit)
            .put("preeditCursorBegin", edit.preeditCursorBegin)
            .put("preeditCursorEnd", edit.preeditCursorEnd)
    )

    fun close(window: Int): ByteArray = json(JSONObject().put("type", "close").put("id", window.toUInt().toLong()))

    /** Moves [window] into the terminal tab with agent id [tab], or "" to its own task. */
    fun move(window: Int, tab: String): ByteArray = json(JSONObject().put("type", "move").put("id", window.toUInt().toLong()).put("tab", tab))

    /** Asks for icon [key] rendered at [size] × [size] pixels. */
    fun icon(key: String, size: Int): ByteArray = json(JSONObject().put("type", "icon").put("icon", key).put("size", size))

    /** Starts entry [app] (its [action], or "" for none) as launch [id]; [tab] "" gives its windows their own task. */
    fun launch(id: String, app: String, action: String, tab: String): ByteArray = json(JSONObject().put("type", "launch").put("id", id).put("app", app).put("action", action).put("tab", tab))

    fun launchCancel(id: String): ByteArray = json(JSONObject().put("type", "launch-cancel").put("id", id))

    fun json(o: JSONObject): ByteArray = Frames.encode(GuiWire.JSON, o.toString().toByteArray(Charsets.UTF_8))

    fun presented(window: Int, seq: Int): ByteArray = binary(GuiWire.PRESENTED, 8) { putInt(window).putInt(seq) }

    /** The app needs a keyframe for [surface], which is in video. */
    fun videoKeyframe(surface: Int): ByteArray = json(JSONObject().put("type", "video-keyframe").put("surface", surface.u))

    /** The app can't decode [surface]: the compositor sends it as pixels until [videoResume]. */
    fun videoPixels(surface: Int): ByteArray = json(JSONObject().put("type", "video-pixels").put("surface", surface.u))

    fun videoResume(surface: Int): ByteArray = json(JSONObject().put("type", "video-resume").put("surface", surface.u))

    /** The app has copied PAGES commit [seq]'s pages. */
    fun released(seq: Int): ByteArray = binary(GuiWire.RELEASED, 4) { putInt(seq) }

    fun pointerMotion(window: Int, x: Float, y: Float): ByteArray = binary(GuiWire.POINTER_MOTION, 12) { putInt(window).putFloat(x).putFloat(y) }

    /** [button]: a BTN_* code. */
    fun pointerButton(window: Int, x: Float, y: Float, button: Int, pressed: Boolean): ByteArray = binary(GuiWire.POINTER_BUTTON, 17) { putInt(window).putFloat(x).putFloat(y).putInt(button).put(if (pressed) 1 else 0) }

    /** Positive [dx]/[dy] scroll right and down (Wayland's direction); [stop] bit 0 horizontal, bit 1 vertical. */
    fun pointerAxis(window: Int, x: Float, y: Float, source: Int, stop: Int, dx: Float, dy: Float, v120x: Int, v120y: Int): ByteArray = binary(GuiWire.POINTER_AXIS, 30) {
        putInt(window).putFloat(x).putFloat(y).put(source.toByte()).put(stop.toByte()).putFloat(dx).putFloat(dy).putInt(v120x).putInt(v120y)
    }

    fun pointerLeave(window: Int): ByteArray = binary(GuiWire.POINTER_LEAVE, 4) { putInt(window) }

    /** [key]: a Linux evdev KEY_* code. */
    fun key(window: Int, key: Int, pressed: Boolean): ByteArray = binary(GuiWire.KEY, 9) { putInt(window).putInt(key).put(if (pressed) 1 else 0) }

    /** [mods]: MOD_* bits. */
    fun modifiers(window: Int, mods: Int): ByteArray = binary(GuiWire.MODIFIERS, 5) { putInt(window).put(mods.toByte()) }

    fun touchDown(window: Int, id: Int, x: Float, y: Float): ByteArray = binary(GuiWire.TOUCH_DOWN, 16) { putInt(window).putInt(id).putFloat(x).putFloat(y) }

    fun touchUp(window: Int, id: Int): ByteArray = binary(GuiWire.TOUCH_UP, 8) { putInt(window).putInt(id) }

    fun touchMotion(window: Int, id: Int, x: Float, y: Float): ByteArray = binary(GuiWire.TOUCH_MOTION, 16) { putInt(window).putInt(id).putFloat(x).putFloat(y) }

    fun touchCancel(window: Int): ByteArray = binary(GuiWire.TOUCH_CANCEL, 4) { putInt(window) }

    fun touchFrame(window: Int): ByteArray = binary(GuiWire.TOUCH_FRAME, 4) { putInt(window) }

    private inline fun binary(type: Int, size: Int, fill: ByteBuffer.() -> Unit): ByteArray {
        val b = ByteBuffer.allocate(5 + size).put(type.toByte()).putInt(size)
        b.fill()
        check(!b.hasRemaining()) { "frame 0x${type.toString(16)} short of $size bytes" }
        return b.array()
    }
}

/** The Android window's state for a toplevel, as the `window` message carries it. */
data class WindowState(
    val id: Int,
    val width: Int,
    val height: Int,
    val scale: Float,
    val focused: Boolean,
    val visible: Boolean,
    val maximized: Boolean,
    val fullscreen: Boolean = false
)

/**
 * An `ime` message's edit: delete around the client's cursor, insert
 * [commit], and show [preedit] with its cursor at [preeditCursorBegin] to
 * [preeditCursorEnd]. Lengths and positions are UTF-8 bytes.
 */
data class ImeEdit(
    val deleteBefore: Int = 0,
    val deleteAfter: Int = 0,
    val commit: String = "",
    val preedit: String = "",
    val preeditCursorBegin: Int = Utf8.length(preedit),
    val preeditCursorEnd: Int = preeditCursorBegin
)

/** A text input's state, as `text-input` carries it: offsets converted to UTF-16 indices into [text]. */
data class TextInputState(
    /** 0 for none. */
    val window: Int,
    /** 0 for none. */
    val session: Int,
    val applied: Int,
    /** Null when the client sent no surrounding text. */
    val text: String?,
    val cursor: Int,
    val anchor: Int,
    val purpose: String,
    val hints: Set<String>,
    /** In window pixels; null when the client set none. */
    val cursorRect: PixelRect?
) {
    val active: Boolean get() = window != 0 && session != 0

    /** Whether it's a text input of window [id] that has the focus. */
    fun isIn(id: Int): Boolean = active && window == id

    companion object {
        val NONE = TextInputState(0, 0, 0, null, 0, 0, "normal", emptySet(), null)
    }
}

data class PixelRect(val x: Int, val y: Int, val width: Int, val height: Int)

/** One surface commit, its COMMIT_DATA frames gathered. Ids are u32s held as Int bit patterns. */
class Commit(
    val flags: Int,
    val surface: Int,
    val window: Int,
    val seq: Int,
    val z: Int,
    val format: Int,
    val encoding: Int,
    val transform: Int,
    val x: Int,
    val y: Int,
    val dstWidth: Int,
    val dstHeight: Int,
    val width: Int,
    val height: Int,
    val srcX: Int,
    val srcY: Int,
    val srcWidth: Int,
    val srcHeight: Int,
    val scroll: Int,
    /** x, y, w, h per rect, in buffer pixels. */
    val rects: IntArray,
    /** The pixel data as sent: raw, concatenated zstd frames, or guest pages. */
    val data: ByteArray,
    val hash: Long
) {
    val buffer: Boolean get() = flags and GuiWire.FLAG_BUFFER != 0
    val full: Boolean get() = flags and GuiWire.FLAG_FULL != 0
    val scrolled: Boolean get() = flags and GuiWire.FLAG_SCROLL != 0
    val hashed: Boolean get() = flags and GuiWire.FLAG_HASH != 0
    val grouped: Boolean get() = flags and GuiWire.FLAG_GROUPED != 0
    val hidden: Boolean get() = flags and GuiWire.FLAG_HIDDEN != 0
    val rectCount: Int get() = rects.size / 4

    /** A VIDEO commit: [data] is one H.264 access unit, a keyframe when [full]. */
    val video: Boolean get() = buffer && encoding == GuiWire.ENCODING_VIDEO

    /** The decompressed data's exact length: every rect's rows, packed. */
    val pixelBytes: Long get() = (0 until rectCount).sumOf { rects[it * 4 + 2].toLong() * rects[it * 4 + 3] * 4 }
}

sealed interface GuiMessage {
    data class Hello(val version: Int, val compositor: String, val instance: String) : GuiMessage
    data class Error(val message: String) : GuiMessage
    data class Toplevel(
        val id: Int,
        val parent: Int,
        val title: String,
        val appId: String,
        val width: Int,
        val height: Int,
        val minWidth: Int,
        val minHeight: Int,
        val maxWidth: Int,
        val maxHeight: Int,
        val decoration: String,
        /** The window it draws in: its own [id] for a window, the topmost ancestor's for a dialog. */
        val window: Int = id,
        /** The app-list entry it belongs to, or "". */
        val app: String = "",
        /** The launch it was bound to when it first mapped, or "". */
        val launch: String = "",
        /** "" for its own task, else the terminal tab it follows. */
        val tab: String = "",
        /** The scale its pixel sizes were computed with; 0 from a compositor that didn't say. */
        val scale: Float = 0f,
        /** Whether its client has a wl_touch. */
        val touch: Boolean = false
    ) : GuiMessage {
        val isDialog: Boolean get() = window != id
    }
    data class ToplevelRemoved(val id: Int) : GuiMessage
    data class ToplevelRequest(val id: Int, val request: String) : GuiMessage

    /** [toplevel]: the toplevel whose tree it's in (0 from a compositor that didn't say). */
    data class Surface(val id: Int, val window: Int, val role: String, val parent: Int, val toplevel: Int = 0) : GuiMessage
    data class SurfaceRemoved(val id: Int) : GuiMessage
    data class Cursor(val window: Int, val name: String) : GuiMessage
    data object Ready : GuiMessage
    class Apps(val apps: List<AppEntry>) : GuiMessage

    /** An ICON answer: an empty [png] means the guest has no icon there. */
    class Icon(val key: String, val size: Int, val png: ByteArray) : GuiMessage
    data class LaunchStarted(val id: String) : GuiMessage
    data class LaunchFailed(val id: String, val reason: String, val message: String) : GuiMessage

    /** A client activated [window]; [launch] is the launch whose token it was, or "". */
    data class Activate(val window: Int, val launch: String) : GuiMessage

    data class TextInput(val state: TextInputState) : GuiMessage

    /** Commits applied atomically: every one but the last had GROUPED set. */
    class Group(val commits: List<Commit>) : GuiMessage
}

/**
 * Reads compositor → app frames into [GuiMessage]s. Unknown frame types,
 * JSON types and fields are skipped; any other violation throws
 * [GuiProtocolException], a VIDEO commit's unit failing [H264Unit] included,
 * so none reaches a decoder. [video]: the hello offered VIDEO commits. Not
 * thread-safe: one reader thread.
 */
class GuiReader(private val input: InputStream, private val video: Boolean = false) {
    private var lastSeq = 0L

    /** The next message, or null at a clean end of stream. */
    fun next(): GuiMessage? {
        val group = ArrayList<Commit>()
        var groupStart = 0L
        while (true) {
            val f = Frames.read(input) ?: return null
            GuiStats.add("bytesRead", f.payload.size + 5L)
            when (f.type) {
                GuiWire.JSON -> {
                    if (group.isNotEmpty()) throw GuiProtocolException("JSON inside a commit group")
                    parseJson(f.payload)?.let { return it }
                }

                GuiWire.COMMIT -> {
                    if (group.isEmpty()) groupStart = System.nanoTime()
                    val c = readCommit(f.payload)
                    if (group.any { it.surface == c.surface }) throw GuiProtocolException("surface ${c.surface.u} twice in a group")
                    group += c
                    if (!c.grouped) {
                        // From the end of its first frame: the wait for that frame is idle time too.
                        GuiStats.record("groupRead", System.nanoTime() - groupStart)
                        return GuiMessage.Group(group)
                    }
                }

                GuiWire.COMMIT_DATA -> throw GuiProtocolException("COMMIT_DATA outside a commit")

                GuiWire.ICON -> {
                    if (group.isNotEmpty()) throw GuiProtocolException("ICON inside a commit group")
                    return readIcon(f.payload)
                }
            }
        }
    }

    private fun parseJson(payload: ByteArray): GuiMessage? {
        val o = try {
            JSONObject(String(payload, Charsets.UTF_8))
        } catch (e: JSONException) {
            throw GuiProtocolException("malformed JSON: ${e.message}")
        }
        return try {
            when (o.optString("type")) {
                "hello" -> GuiMessage.Hello(o.getInt("version"), o.optString("compositor"), o.getString("instance"))

                "error" -> GuiMessage.Error(o.optString("message"))

                "toplevel" -> GuiMessage.Toplevel(
                    id = o.id("id"),
                    parent = o.optId("parent"),
                    title = o.optString("title"),
                    appId = o.optString("appId"),
                    width = o.optInt("width"),
                    height = o.optInt("height"),
                    minWidth = o.optInt("minWidth"),
                    minHeight = o.optInt("minHeight"),
                    maxWidth = o.optInt("maxWidth"),
                    maxHeight = o.optInt("maxHeight"),
                    decoration = o.optString("decoration"),
                    window = o.optId("window").takeIf { it != 0 } ?: o.id("id"),
                    app = o.optString("app"),
                    launch = o.optString("launch"),
                    tab = o.optString("tab"),
                    scale = o.optDouble("scale", 0.0).toFloat().takeIf { it.isFinite() && it > 0f } ?: 0f,
                    touch = o.optBoolean("touch")
                )

                "toplevel-removed" -> GuiMessage.ToplevelRemoved(o.id("id"))

                "toplevel-request" -> GuiMessage.ToplevelRequest(o.id("id"), o.optString("request"))

                "surface" -> GuiMessage.Surface(o.id("id"), o.id("window"), o.optString("role"), o.optId("parent"), o.optId("toplevel"))

                "surface-removed" -> GuiMessage.SurfaceRemoved(o.id("id"))

                "cursor" -> GuiMessage.Cursor(o.optId("window"), o.optString("name"))

                "ready" -> GuiMessage.Ready

                "apps" -> GuiMessage.Apps(AppEntry.parseList(o.getJSONArray("apps")))

                "launch-started" -> GuiMessage.LaunchStarted(o.getString("id"))

                "launch-failed" -> GuiMessage.LaunchFailed(o.getString("id"), o.optString("reason"), o.optString("message"))

                "activate" -> GuiMessage.Activate(o.id("window"), o.optString("launch"))

                "text-input" -> GuiMessage.TextInput(textInputOf(o))

                else -> null
            }
        } catch (e: JSONException) {
            throw GuiProtocolException("${o.optString("type")}: ${e.message}")
        }
    }

    /** `[size u16][keyLength u8][key][png]`. */
    private fun readIcon(payload: ByteArray): GuiMessage.Icon {
        if (payload.size < 3) throw GuiProtocolException("ICON ${payload.size} bytes")
        val size = ((payload[0].toInt() and 0xff) shl 8) or (payload[1].toInt() and 0xff)
        val keyLength = payload[2].toInt() and 0xff
        if (3 + keyLength > payload.size) throw GuiProtocolException("ICON key past its frame")
        val key = String(payload, 3, keyLength, Charsets.UTF_8)
        if (!validIconKey(key)) throw GuiProtocolException("ICON key '$key'")
        return GuiMessage.Icon(key, size, payload.copyOfRange(3 + keyLength, payload.size))
    }

    private fun readCommit(payload: ByteArray): Commit {
        if (payload.size < GuiWire.COMMIT_HEADER_SIZE) throw GuiProtocolException("commit header ${payload.size} bytes")
        val b = ByteBuffer.wrap(payload)
        val headerSize = b.getShort(0).toInt() and 0xffff
        val flags = b.getShort(2).toInt() and 0xffff
        val surface = b.getInt(4)
        val window = b.getInt(8)
        val seq = b.getInt(12)
        val z = b.getShort(16).toInt() and 0xffff
        val format = b.get(18).toInt() and 0xff
        val encoding = b.get(19).toInt() and 0xff
        val transform = b.get(20).toInt() and 0xff
        val x = b.getInt(24)
        val y = b.getInt(28)
        val dstWidth = b.u32(32)
        val dstHeight = b.u32(36)
        val width = b.u32(40)
        val height = b.u32(44)
        val srcX = b.u32(48)
        val srcY = b.u32(52)
        val srcWidth = b.u32(56)
        val srcHeight = b.u32(60)
        val scroll = b.getInt(64)
        val rectCount = b.u32(68)
        val dataLength = b.getInt(72).toLong() and 0xffffffffL
        val hash = b.getLong(80)

        val seqU = seq.toLong() and 0xffffffffL
        if (seqU <= lastSeq) throw GuiProtocolException("commit seq $seqU after $lastSeq")
        lastSeq = seqU
        if (headerSize < GuiWire.COMMIT_HEADER_SIZE) throw GuiProtocolException("commit headerSize $headerSize")
        if (rectCount > GuiWire.MAX_RECTS) throw GuiProtocolException("commit with $rectCount rects")
        val rectsEnd = headerSize.toLong() + 16L * rectCount
        if (rectsEnd > payload.size) throw GuiProtocolException("commit rects past its frame")
        val buffer = flags and GuiWire.FLAG_BUFFER != 0
        val hidden = flags and GuiWire.FLAG_HIDDEN != 0
        if (hidden && buffer) throw GuiProtocolException("commit both HIDDEN and BUFFER")
        if (!buffer && (rectCount != 0 || dataLength != 0L)) throw GuiProtocolException("commit without BUFFER carries data")
        if (!buffer && flags and (GuiWire.FLAG_FULL or GuiWire.FLAG_SCROLL) != 0) throw GuiProtocolException("FULL or SCROLL without BUFFER")
        if (flags and GuiWire.FLAG_FULL != 0 && flags and GuiWire.FLAG_SCROLL != 0) throw GuiProtocolException("commit both FULL and SCROLL")

        val rects = IntArray(rectCount * 4)
        for (i in rects.indices) rects[i] = b.u32(headerSize + i * 4)
        if (buffer) {
            if (width !in 1..GuiWire.MAX_DIMENSION || height !in 1..GuiWire.MAX_DIMENSION || width.toLong() * height * 4 > GuiWire.MAX_BUFFER_BYTES) {
                throw GuiProtocolException("buffer ${width}x$height")
            }
            if (format != GuiWire.FORMAT_RGBA8888 && format != GuiWire.FORMAT_RGBX8888) throw GuiProtocolException("pixel format $format")
            when (encoding) {
                GuiWire.ENCODING_RAW, GuiWire.ENCODING_ZSTD, GuiWire.ENCODING_PAGES -> {}

                GuiWire.ENCODING_VIDEO -> {
                    if (!video) throw GuiProtocolException("a VIDEO commit on a link that didn't offer it")
                    if (format != GuiWire.FORMAT_RGBX8888) throw GuiProtocolException("a VIDEO commit of format $format")
                    if (flags and (GuiWire.FLAG_SCROLL or GuiWire.FLAG_HASH) != 0) throw GuiProtocolException("a VIDEO commit with SCROLL or HASH")
                    if (rectCount != 1 || rects[0] != 0 || rects[1] != 0 || rects[2] != width || rects[3] != height) {
                        throw GuiProtocolException("a VIDEO commit whose rect isn't the buffer")
                    }
                }

                else -> throw GuiProtocolException("encoding $encoding")
            }
            if (rectCount == 0) throw GuiProtocolException("BUFFER commit without rects")
            for (i in 0 until rectCount) {
                val rx = rects[i * 4].toLong()
                val ry = rects[i * 4 + 1].toLong()
                val rw = rects[i * 4 + 2].toLong()
                val rh = rects[i * 4 + 3].toLong()
                if (rx + rw > width || ry + rh > height) throw GuiProtocolException("rect $rx,$ry ${rw}x$rh outside ${width}x$height")
            }
            if (flags and GuiWire.FLAG_FULL != 0 && (rectCount != 1 || rects[0] != 0 || rects[1] != 0 || rects[2] != width || rects[3] != height)) {
                throw GuiProtocolException("FULL commit whose rect isn't the buffer")
            }
        }

        var pixelBytes = 0L
        for (i in 0 until rectCount) pixelBytes += rects[i * 4 + 2].toLong() * rects[i * 4 + 3] * 4
        // Rects may overlap, but the compositor keeps their sum within the buffer's size.
        if (pixelBytes > GuiWire.MAX_BUFFER_BYTES) throw GuiProtocolException("commit $seqU with $pixelBytes pixel bytes")
        val most = when {
            !buffer -> 0L

            encoding == GuiWire.ENCODING_VIDEO -> GuiWire.MAX_VIDEO_COMMIT.toLong()

            encoding == GuiWire.ENCODING_RAW -> pixelBytes

            encoding == GuiWire.ENCODING_PAGES -> 4 + 8 * ((pixelBytes + GuiWire.GUEST_PAGE - 1) / GuiWire.GUEST_PAGE)

            // zstd's worst-case expansion, with room for many small frames.
            else -> pixelBytes + pixelBytes / 128 + (1L shl 20)
        }
        val unit = buffer && encoding == GuiWire.ENCODING_VIDEO
        if ((encoding != GuiWire.ENCODING_ZSTD && !unit && dataLength != most) || dataLength > most || (unit && dataLength == 0L)) {
            throw GuiProtocolException("commit $seqU has $dataLength data bytes for $pixelBytes pixel bytes")
        }
        val data = if (encoding == GuiWire.ENCODING_RAW) SpareArrays.take(dataLength.toInt()) else ByteArray(dataLength.toInt())
        val first = (payload.size - rectsEnd).toInt().coerceAtMost(data.size)
        System.arraycopy(payload, rectsEnd.toInt(), data, 0, first)
        var have = first
        while (have < data.size) {
            val f = Frames.read(input) ?: throw GuiProtocolException("stream ended inside commit $seqU")
            GuiStats.add("bytesRead", f.payload.size + 5L)
            if (f.type != GuiWire.COMMIT_DATA) throw GuiProtocolException("frame 0x${f.type.toString(16)} inside commit $seqU")
            if (f.payload.size < 4) throw GuiProtocolException("COMMIT_DATA ${f.payload.size} bytes")
            val dseq = ByteBuffer.wrap(f.payload).getInt(0)
            if (dseq != seq) throw GuiProtocolException("COMMIT_DATA for ${dseq.u} inside commit $seqU")
            val n = f.payload.size - 4
            if (n > data.size - have) throw GuiProtocolException("COMMIT_DATA past commit $seqU's dataLength")
            System.arraycopy(f.payload, 4, data, have, n)
            have += n
        }

        if (unit) {
            // The SPS crops to each side rounded up to even; an odd side's last column or row is padding.
            H264Unit.problem(data, flags and GuiWire.FLAG_FULL != 0, even(width), even(height))?.let { throw GuiProtocolException("VIDEO commit $seqU: $it") }
        }

        return Commit(
            flags, surface, window, seq, z, format, encoding, transform, x, y, dstWidth, dstHeight, width, height,
            srcX, srcY, srcWidth, srcHeight, scroll, rects, data, hash
        )
    }
}

/** [side] rounded up to even: a VIDEO commit's picture size, as its SPS crops it. */
internal fun even(side: Int): Int = side + (side and 1)

/** A `text-input` message, the same from the compositor and the video bridge. */
internal fun textInputOf(o: JSONObject): TextInputState {
    val text = if (o.isNull("text")) null else o.optString("text")
    val rect = o.optJSONObject("cursorRect")?.let {
        PixelRect(it.optInt("x"), it.optInt("y"), it.optInt("width").coerceAtLeast(0), it.optInt("height").coerceAtLeast(0))
    }
    val hints = o.optJSONArray("hints")?.let { a -> (0 until a.length()).map { a.optString(it) }.toSet() }.orEmpty()
    return TextInputState(
        window = o.optId("window"),
        session = o.optLong("session").coerceIn(0, Int.MAX_VALUE.toLong()).toInt(),
        applied = o.optLong("applied").coerceIn(0, Int.MAX_VALUE.toLong()).toInt(),
        text = text,
        cursor = text?.let { Utf8.index(it, o.optInt("cursor")) } ?: 0,
        anchor = text?.let { Utf8.index(it, o.optInt("anchor")) } ?: 0,
        purpose = o.optString("purpose", "normal"),
        hints = hints,
        cursorRect = rect
    )
}

private fun ByteBuffer.u32(index: Int): Int {
    val v = getInt(index)
    if (v < 0) throw GuiProtocolException("field at $index out of range: ${v.toLong() and 0xffffffffL}")
    return v
}

private fun JSONObject.id(key: String): Int {
    val v = getLong(key)
    if (v !in 1..0xffffffffL) throw GuiProtocolException("$key $v")
    return v.toInt()
}

private fun JSONObject.optId(key: String): Int {
    val v = optLong(key)
    if (v !in 0..0xffffffffL) throw GuiProtocolException("$key $v")
    return v.toInt()
}

/** A u32 id for logs. */
internal val Int.u: Long get() = toLong() and 0xffffffffL
