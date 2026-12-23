package dev.nickolaj.pocketnix.gui

import android.graphics.Bitmap
import androidx.core.graphics.createBitmap
import java.nio.ByteBuffer
import kotlin.math.floor
import kotlin.math.roundToInt

/** An opaque picture, [width] × 4 bytes a row in a Bitmap's ARGB_8888 memory order: R, G, B, A. */
internal class Still(val width: Int, val height: Int) {
    val pixels = ByteArray(width * height * 4).also { for (i in 3 until it.size step 4) it[i] = OPAQUE }

    fun bitmap(): Bitmap = createBitmap(width, height, Bitmap.Config.ARGB_8888).also { it.copyPixelsFromBuffer(ByteBuffer.wrap(pixels)) }

    /** Draws [s] over what's here, at [scale] of the window. */
    private fun draw(s: GuiState.Surface, scale: Float) {
        val from = s.content.pixels ?: return
        val buffer = Upright.of(s.transform, s.content.width, s.content.height)
        val srcW = if (s.srcWidth > 0) s.srcWidth else buffer.width
        val srcH = if (s.srcHeight > 0) s.srcHeight else buffer.height
        val across = Samples.of(width, scale, s.x, if (s.dstWidth > 0) s.dstWidth else srcW, s.srcX, srcW, buffer.width) ?: return
        val down = Samples.of(height, scale, s.y, if (s.dstHeight > 0) s.dstHeight else srcH, s.srcY, srcH, buffer.height) ?: return
        val opaque = s.content.format == GuiWire.FORMAT_RGBX8888
        for (i in down.near.indices) {
            val top = buffer.start + down.near[i] * buffer.down
            val bottom = buffer.start + down.far[i] * buffer.down
            val fy = down.share[i]
            var to = ((down.first + i) * width + across.first) * 4
            for (j in across.near.indices) {
                val left = across.near[j] * buffer.across
                val right = across.far[j] * buffer.across
                val fx = across.share[j]
                val a = (top + left) * 4
                val b = (top + right) * 4
                val c = (bottom + left) * 4
                val d = (bottom + right) * 4
                val under = if (opaque) 0 else 255 - mix(from, a + 3, b + 3, c + 3, d + 3, fx, fy)
                for (k in 0 until 3) {
                    // Premultiplied, so its own colour counts whole.
                    val over = mix(from, a + k, b + k, c + k, d + k, fx, fy) + ((pixels[to + k].toInt() and 0xff) * under + 127) / 255
                    pixels[to + k] = over.coerceAtMost(255).toByte()
                }
                to += 4
            }
        }
    }

    /** Where a surface's rows, or its columns, land in the still: [near] and [far] are the two that make pixel [first] + i, [far] with [share] of [ONE]. */
    private class Samples(val first: Int, val near: IntArray, val far: IntArray, val share: IntArray) {
        companion object {
            /** For [size] pixels at [scale] of a window that has [src] pixels from [srcAt], of [limit], over [dst] at [dstAt]; null when none shows. */
            fun of(size: Int, scale: Float, dstAt: Int, dst: Int, srcAt: Int, src: Int, limit: Int): Samples? {
                // A pixel belongs to what its centre is in.
                val first = ceilOf(dstAt * scale - 0.5f).coerceIn(0, size)
                val end = ceilOf((dstAt.toFloat() + dst) * scale - 0.5f).coerceIn(first, size)
                val lowest = srcAt.coerceIn(0, limit)
                val highest = (srcAt.toLong() + src).coerceIn(0L, limit.toLong()).toInt() - 1
                if (end == first || highest < lowest) return null
                val s = Samples(first, IntArray(end - first), IntArray(end - first), IntArray(end - first))
                for (i in s.near.indices) {
                    val at = srcAt + ((first + i + 0.5f) / scale - dstAt) * src / dst - 0.5f
                    val near = floor(at)
                    s.near[i] = near.toInt().coerceIn(lowest, highest)
                    s.far[i] = (near.toInt() + 1).coerceIn(lowest, highest)
                    s.share[i] = ((at - near) * ONE).toInt()
                }
                return s
            }

            private fun ceilOf(v: Float) = -floor(-v).toInt()
        }
    }

    /** Where a buffer's pixels are once its `wl_output.transform` is undone: ([across], [down]) steps from pixel [start]. */
    private class Upright(val width: Int, val height: Int, val start: Int, val across: Int, val down: Int) {
        companion object {
            fun of(transform: Int, w: Int, h: Int) = when (transform) {
                1 -> Upright(h, w, (h - 1) * w, -w, 1)
                2 -> Upright(w, h, w * h - 1, -1, -w)
                3 -> Upright(h, w, w - 1, w, -1)
                4 -> Upright(w, h, w - 1, -1, w)
                5 -> Upright(h, w, 0, w, 1)
                6 -> Upright(w, h, (h - 1) * w, 1, -w)
                7 -> Upright(h, w, w * h - 1, -w, -1)
                else -> Upright(w, h, 0, 1, w)
            }
        }
    }

    companion object {
        private const val OPAQUE = 0xff.toByte()
        private const val ONE = 256

        private fun mix(p: ByteArray, a: Int, b: Int, c: Int, d: Int, fx: Int, fy: Int): Int {
            val top = (p[a].toInt() and 0xff) * (ONE - fx) + (p[b].toInt() and 0xff) * fx
            val bottom = (p[c].toInt() and 0xff) * (ONE - fx) + (p[d].toInt() and 0xff) * fx
            return (top * (ONE - fy) + bottom * fy + ONE * ONE / 2) / (ONE * ONE)
        }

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
            return Still(w, h).also { still -> for (s in surfaces.sortedBy { it.z }) still.draw(s, scale) }
        }
    }
}
