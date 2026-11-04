// The app's side of the video stream; docs/video-protocol.md is the contract.
package dev.nickolaj.pocketnix.gui

import dev.nickolaj.pocketnix.agent.Frames
import dev.nickolaj.pocketnix.agent.Protocol
import dev.nickolaj.pocketnix.agent.Wire
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** A violation of the video stream: the connection is closed, and the next one costs a keyframe. */
class VideoProtocolException(message: String) : IOException(message)

/** What the app sends on a video stream, beyond the GUI protocol's input frames ([Gui]). */
internal object Video {
    /** The one window a video stream has: every input frame names it. */
    const val WINDOW = 1

    const val CODEC_H264 = "h264"

    /** The stream's Hello: encode [width] × [height], at desktop scale [scale]. */
    fun hello(app: String, width: Int, height: Int, scale: Float): JSONObject = Protocol.hello(Wire.STREAM_VIDEO, app) {
        put("width", width)
        put("height", height)
        put("scale", scale.toDouble())
        put("codecs", JSONArray().put(CODEC_H264))
    }

    fun output(width: Int, height: Int, scale: Float): ByteArray = Gui.json(JSONObject().put("type", "output").put("width", width).put("height", height).put("scale", scale.toDouble()))

    fun close(): ByteArray = Gui.json(JSONObject().put("type", "close"))

    fun keyframe(): ByteArray = Frames.encode(VideoWire.KEYFRAME, ByteArray(0))

    /** Answers every unit up to [seq]. */
    fun presented(seq: Long): ByteArray = Frames.encode(VideoWire.PRESENTED, ByteBuffer.allocate(8).putLong(seq).array())
}

/** The bridge's answer to the stream's Hello. */
internal data class VideoAnswer(val width: Int, val height: Int, val scale: Float, val codec: String, val touch: Boolean, val instance: String) {
    companion object {
        /** @throws VideoProtocolException for a size, scale or codec the Hello didn't allow */
        fun parse(o: JSONObject): VideoAnswer {
            val a = VideoAnswer(
                o.optInt("width"),
                o.optInt("height"),
                o.optDouble("scale", 0.0).toFloat(),
                o.optString("codec"),
                o.optBoolean("touch"),
                o.optString("instance")
            )
            if (a.width <= 0 || a.height <= 0 || !(a.scale > 0f)) throw VideoProtocolException("an answer of ${a.width}x${a.height} at ${a.scale}")
            if (a.codec != Video.CODEC_H264) throw VideoProtocolException("an answer with codec '${a.codec}'")
            return a
        }
    }
}

/** One thing the bridge said on a stream, after its answer. */
internal sealed interface VideoMessage {
    /** One access unit, whole. */
    class AccessUnit(val seq: Long, val pts: Long, val keyframe: Boolean, val data: ByteArray) : VideoMessage

    /** What's in force from the next unit, a keyframe. */
    data class Output(val width: Int, val height: Int, val scale: Float) : VideoMessage

    data class TextInput(val state: TextInputState) : VideoMessage

    /** The desktop ended by itself; the stream ends next. */
    data object Ended : VideoMessage
}

/**
 * Reads bridge → app frames into [VideoMessage]s, on a stream answered with
 * [width] × [height]. Unknown frame types, JSON types and fields are skipped;
 * any other violation throws [VideoProtocolException], a unit that fails
 * [H264Unit]'s check included, so no such unit reaches a decoder. Not
 * thread-safe: one reader thread.
 */
internal class VideoReader(private val input: InputStream, private var width: Int, private var height: Int) {
    private var lastSeq = 0L

    /** The next message, or null at a clean end of stream. */
    fun next(): VideoMessage? {
        while (true) {
            val f = Frames.read(input) ?: return null
            when (f.type) {
                GuiWire.JSON -> parseJson(f.payload)?.let { return it }
                VideoWire.UNIT -> return readUnit(f.payload)
                VideoWire.UNIT_DATA -> throw VideoProtocolException("UNIT_DATA outside a unit")
            }
        }
    }

    private fun readUnit(payload: ByteArray): VideoMessage.AccessUnit {
        if (payload.size < UNIT_HEADER) throw VideoProtocolException("UNIT ${payload.size} bytes")
        val b = ByteBuffer.wrap(payload)
        val seq = b.getLong()
        val pts = b.getLong()
        val flags = b.get().toInt()
        val size = b.getInt()
        if (seq != lastSeq + 1) throw VideoProtocolException("unit $seq after $lastSeq")
        lastSeq = seq
        if (size <= 0 || size > VideoWire.MAX_UNIT) throw VideoProtocolException("a unit of $size bytes")
        if (payload.size - UNIT_HEADER > size) throw VideoProtocolException("UNIT holds more than its size")
        val data = ByteArray(size)
        var have = payload.size - UNIT_HEADER
        System.arraycopy(payload, UNIT_HEADER, data, 0, have)
        while (have < size) {
            val f = Frames.read(input) ?: throw EOFException("the stream ended inside unit $seq")
            if (f.type != VideoWire.UNIT_DATA) throw VideoProtocolException("frame ${f.type} inside unit $seq")
            if (f.payload.size < 8) throw VideoProtocolException("UNIT_DATA ${f.payload.size} bytes")
            val of = ByteBuffer.wrap(f.payload).getLong()
            if (of != seq) throw VideoProtocolException("UNIT_DATA of unit $of inside unit $seq")
            val n = f.payload.size - 8
            if (n > size - have) throw VideoProtocolException("unit $seq past its size")
            System.arraycopy(f.payload, 8, data, have, n)
            have += n
        }
        val keyframe = flags and FLAG_KEYFRAME != 0
        H264Unit.problem(data, keyframe, width, height)?.let { throw VideoProtocolException("unit $seq: $it") }
        return VideoMessage.AccessUnit(seq, pts, keyframe, data)
    }

    private fun parseJson(payload: ByteArray): VideoMessage? {
        val o = try {
            JSONObject(String(payload, Charsets.UTF_8))
        } catch (e: JSONException) {
            throw VideoProtocolException("malformed JSON: ${e.message}")
        }
        return when (o.optString("type")) {
            "output" -> VideoMessage.Output(o.optInt("width"), o.optInt("height"), o.optDouble("scale", 0.0).toFloat()).also {
                if (it.width <= 0 || it.height <= 0) throw VideoProtocolException("an output of ${it.width}x${it.height}")
                width = it.width
                height = it.height
            }

            "text-input" -> VideoMessage.TextInput(textInputOf(o))

            "ended" -> VideoMessage.Ended

            else -> null
        }
    }

    private companion object {
        // [seq u64][pts u64][flags u8][size u32]
        const val UNIT_HEADER = 21
        const val FLAG_KEYFRAME = 1
    }
}
