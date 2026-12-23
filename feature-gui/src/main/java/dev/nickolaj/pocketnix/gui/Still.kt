package dev.nickolaj.pocketnix.gui

import android.graphics.Bitmap
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import androidx.core.graphics.createBitmap
import java.nio.ByteBuffer
import kotlin.math.roundToInt

/** What a [Still] is drawn on: a picture that starts out black. */
internal interface StillCanvas {
    /** Draws the part of its buffer that [l] shows over what's there, from a bitmap it copies the whole buffer into. */
    fun draw(l: Still.Layer)

    fun picture(): Bitmap?
}

/**
 * A picture of a window, [width] × [height], as its [layers] from the bottom up, on black. They are the surfaces'
 * own pixels, on loan: it's made, and [given back][giveBack], under the session's lock, and drawn in between without it.
 */
internal class Still(val width: Int, val height: Int, val layers: List<Layer>) {
    /** Where one surface shows: [part] of its buffer, by [place] from the buffer's pixels to the picture's. */
    class Layer(
        private val content: SurfaceContent,
        /** What [content] lent. */
        val pixels: ByteArray,
        /** Left, top, right and bottom. */
        val part: List<Int>,
        /** The nine values of an [android.graphics.Matrix]. */
        val place: List<Float>
    ) {
        // Read now: by the time it's drawn, the content can be a later commit's.
        val width = content.width
        val height = content.height
        val opaque = content.format == GuiWire.FORMAT_RGBX8888

        fun giveBack() = content.giveBack(pixels)
    }

    fun draw(canvas: (width: Int, height: Int) -> StillCanvas): Bitmap? = canvas(width, height).let {
        layers.forEach(it::draw)
        it.picture()
    }

    fun giveBack() = layers.forEach(Layer::giveBack)

    /** What undoes a `wl_output.transform`: [swap] the axes, then mirror the upright picture's across or down. */
    private class Turn(val swap: Boolean, val across: Boolean, val down: Boolean)

    companion object {
        private val TURNS = listOf(
            Turn(swap = false, across = false, down = false),
            Turn(swap = true, across = true, down = false),
            Turn(swap = false, across = true, down = true),
            Turn(swap = true, across = false, down = true),
            Turn(swap = false, across = true, down = false),
            Turn(swap = true, across = false, down = false),
            Turn(swap = false, across = false, down = true),
            Turn(swap = true, across = true, down = true)
        )

        /**
         * A [width] × [height] window with [surfaces], at [scale]. Null when
         * there's nothing to see, and when a surface is in video, whose pixels
         * no one keeps.
         */
        fun of(width: Int, height: Int, surfaces: Collection<GuiState.Surface>, scale: Float): Still? {
            val w = (width * scale).roundToInt()
            val h = (height * scale).roundToInt()
            if (w <= 0 || h <= 0 || w.toLong() * h * 4 > GuiWire.MAX_BUFFER_BYTES) return null
            if (surfaces.any { it.content.video } || surfaces.none { it.mapped }) return null
            return Still(w, h, surfaces.sortedBy { it.z }.mapNotNull { layer(it, scale) })
        }

        private fun layer(s: GuiState.Surface, scale: Float): Layer? {
            val c = s.content
            val turn = TURNS.getOrElse(s.transform) { TURNS[0] }
            // The viewport is in the pixels of the buffer turned upright.
            val across = Axis.of(if (turn.swap) c.height else c.width, turn.across, s.srcX, s.srcWidth, s.x, s.dstWidth, scale) ?: return null
            val down = Axis.of(if (turn.swap) c.width else c.height, turn.down, s.srcY, s.srcHeight, s.y, s.dstHeight, scale) ?: return null
            val (x, y) = if (turn.swap) down to across else across to down
            val place = if (turn.swap) {
                listOf(0f, across.step, across.start, down.step, 0f, down.start, 0f, 0f, 1f)
            } else {
                listOf(across.step, 0f, across.start, 0f, down.step, down.start, 0f, 0f, 1f)
            }
            return Layer(c, c.lend() ?: return null, listOf(x.from, y.from, x.to, y.to), place)
        }
    }

    /** One of the picture's axes: the buffer's pixels [from] until [to] show along it, with pixel p at [start] + p × [step]. */
    private class Axis(val from: Int, val to: Int, val start: Float, val step: Float) {
        companion object {
            /** For [size] pixels, [mirrored] or not, of which [src] (0 for all) from [srcAt] show over [dst] (0 for as many) at [dstAt]; null when none do. */
            fun of(size: Int, mirrored: Boolean, srcAt: Int, src: Int, dstAt: Int, dst: Int, scale: Float): Axis? {
                val shown = if (src > 0) src else size
                val from = srcAt.coerceIn(0, size)
                val to = (srcAt.toLong() + shown).coerceIn(0L, size.toLong()).toInt()
                if (from >= to) return null
                val step = (if (dst > 0) dst else shown) * scale / shown
                val start = dstAt * scale - srcAt * step
                return if (mirrored) Axis(size - to, size - from, start + size * step, -step) else Axis(from, to, start, step)
            }
        }
    }
}

internal class AndroidStillCanvas(width: Int, height: Int) : StillCanvas {
    private val out = createBitmap(width, height)
    private val canvas = Canvas(out).apply { drawColor(Color.BLACK) }

    override fun draw(l: Still.Layer) {
        val buffer = createBitmap(l.width, l.height)
        try {
            // A Bitmap's memory has the wire's order, and premultiplied alpha as it does.
            buffer.copyPixelsFromBuffer(ByteBuffer.wrap(l.pixels))
            val part = l.part.let { (left, top, right, bottom) -> Rect(left, top, right, bottom) }
            val paint = Paint(Paint.FILTER_BITMAP_FLAG)
            canvas.setMatrix(Matrix().apply { setValues(l.place.toFloatArray()) })
            if (l.opaque) {
                // The fourth byte can be anything: colours added to opaque black come out right whatever it is.
                canvas.drawRect(part, Paint().apply { color = Color.BLACK })
                paint.blendMode = BlendMode.PLUS
            }
            canvas.drawBitmap(buffer, part, part, paint)
        } finally {
            buffer.recycle()
        }
    }

    override fun picture(): Bitmap = out
}
