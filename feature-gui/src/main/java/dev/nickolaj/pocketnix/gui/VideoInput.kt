package dev.nickolaj.pocketnix.gui

import java.nio.ByteBuffer
import kotlin.math.max

/** What a desktop of a [viewWidth] × [viewHeight] view asks the bridge for: [width] × [height] pixels at [scale]. */
internal data class StreamAsk(val width: Int, val height: Int, val scale: Float) {
    companion object {
        /**
         * Half of the view's each side, even: decoding costs a phone far less
         * than the view's size would, and the picture scales up to it.
         * [viewScale] is the view's pixels per logical pixel, and a desktop
         * pixel keeps that logical size.
         */
        fun of(viewWidth: Int, viewHeight: Int, viewScale: Float): StreamAsk {
            val w = even(viewWidth)
            return StreamAsk(w, even(viewHeight), viewScale * w / viewWidth)
        }

        private fun even(view: Int) = max(view / STREAM_DIVISOR, 2) and 1.inv()

        private const val STREAM_DIVISOR = 2
    }
}

/** The GUI protocol's input frames as a video stream wants them. */
internal object VideoInput {
    /**
     * [frame] with its positions and scroll deltas multiplied by ([sx], [sy]),
     * from the view's pixels to the stream's. While [settling], between an
     * `output` and its answer, positions would land by the wrong size: a frame
     * that only places something gives null, and a release or a scroll's end
     * still goes. Other frames come back as they are.
     */
    fun adapt(frame: ByteArray, sx: Float, sy: Float, settling: Boolean): ByteArray? {
        when (frame[0].toInt()) {
            GuiWire.POINTER_MOTION -> if (settling) return null

            GuiWire.POINTER_BUTTON -> if (settling && frame[PRESSED] != 0.toByte()) return null

            GuiWire.POINTER_AXIS -> {
                if (settling && frame[AXIS_STOP] == 0.toByte()) return null
                return frame.copyOf().also {
                    ByteBuffer.wrap(it).scale(POINTER_AT, sx, sy).scale(AXIS_DELTAS, sx, sy)
                }
            }

            GuiWire.TOUCH_DOWN, GuiWire.TOUCH_MOTION -> {
                if (settling) return null
                return frame.copyOf().also { ByteBuffer.wrap(it).scale(TOUCH_AT, sx, sy) }
            }

            else -> return frame
        }
        return frame.copyOf().also { ByteBuffer.wrap(it).scale(POINTER_AT, sx, sy) }
    }

    private fun ByteBuffer.scale(at: Int, sx: Float, sy: Float) = apply {
        putFloat(at, getFloat(at) * sx)
        putFloat(at + 4, getFloat(at + 4) * sy)
    }

    // Offsets in a whole frame, past `[type u8][length u32][window u32]`: the layouts are [Gui]'s.
    private const val POINTER_AT = 9
    private const val PRESSED = 21
    private const val AXIS_STOP = 18
    private const val AXIS_DELTAS = 19
    private const val TOUCH_AT = 13
}
