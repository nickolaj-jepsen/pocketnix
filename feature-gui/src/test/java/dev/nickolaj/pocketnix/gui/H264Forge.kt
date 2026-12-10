package dev.nickolaj.pocketnix.gui

import java.io.ByteArrayOutputStream

/** Access units made to order, forged ones included: enough for [H264Unit]'s check, which reads no slice data. */
internal object H264Forge {
    val PPS = byteArrayOf(0x68, 0xce.toByte(), 0x06, 0xf2.toByte())
    val IDR = byteArrayOf(0x65, 0x88.toByte(), 0x84.toByte(), 0x21)
    val SLICE = byteArrayOf(0x41, 0x9a.toByte(), 0x24, 0x6c)
    val SEI = byteArrayOf(0x06, 0x05, 0x01, 0x80.toByte())
    val AUD = byteArrayOf(0x09, 0x10)

    /** Annex B: each NAL unit behind a start code. */
    fun unit(vararg nals: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (n in nals) {
            out.write(byteArrayOf(0, 0, 0, 1))
            out.write(n)
        }
        return out.toByteArray()
    }

    fun keyframe(width: Int, height: Int): ByteArray = unit(sps(width, height), PPS, IDR)

    fun delta(): ByteArray = unit(SLICE)

    /**
     * An SPS cropping to [width] × [height], from the macroblocks that needs,
     * plus [extraMbs] on each side. The other parameters forge what they name.
     */
    fun sps(
        width: Int,
        height: Int,
        extraMbs: Int = 0,
        profile: Int = 100,
        chroma: Int = 1,
        lumaDepth: Int = 8,
        chromaDepth: Int = 8,
        frameMbsOnly: Boolean = true,
        cropLeft: Int = 0,
        cropTop: Int = 0,
        scalingLists: Boolean = false,
        level: Int = 31,
        spsId: Int = 0,
        direct8x8: Boolean = true,
        /** pic_order_cnt_type 1 with this many reference frames in its cycle; type 2 when null. */
        pocCycle: Int? = null,
        refs: Int = 1
    ): ByteArray {
        val mbsWide = (width + 15) / 16 + extraMbs
        val mbsHigh = (height + 15) / 16 + extraMbs
        val b = BitWriter()
        b.bits(profile, 8)
        b.bits(0, 8)
        b.bits(level, 8)
        b.ue(spsId)
        if (profile == 100) {
            b.ue(chroma)
            b.ue(lumaDepth - 8)
            b.ue(chromaDepth - 8)
            b.bits(0, 1)
            b.bits(if (scalingLists) 1 else 0, 1)
            if (scalingLists) {
                // The first list present, with its first delta ending it; the other seven absent.
                b.bits(1, 1)
                b.se(-8)
                repeat(7) { b.bits(0, 1) }
            }
        }
        b.ue(0)
        if (pocCycle == null) {
            b.ue(2)
        } else {
            b.ue(1)
            b.bits(0, 1)
            b.se(0)
            b.se(0)
            b.ue(pocCycle)
            repeat(pocCycle) { b.se(1) }
        }
        b.ue(refs)
        b.bits(0, 1)
        b.ue(mbsWide - 1)
        b.ue(mbsHigh - 1)
        b.bits(if (frameMbsOnly) 1 else 0, 1)
        if (!frameMbsOnly) b.bits(0, 1)
        b.bits(if (direct8x8) 1 else 0, 1)
        val right = mbsWide * 16 - width - cropLeft
        val bottom = mbsHigh * 16 - height - cropTop
        val crops = right != 0 || bottom != 0 || cropLeft != 0 || cropTop != 0
        b.bits(if (crops) 1 else 0, 1)
        if (crops) {
            b.ue(cropLeft / 2)
            b.ue(right / 2)
            b.ue(cropTop / 2)
            b.ue(bottom / 2)
        }
        b.bits(0, 1)
        b.bits(1, 1)
        return byteArrayOf(0x67) + b.escaped()
    }

    /** A PPS with [sliceGroups] slice groups, cut to [bytes] bytes if given. */
    fun pps(sliceGroups: Int = 1, bytes: Int? = null): ByteArray {
        val b = BitWriter()
        b.ue(0)
        b.ue(0)
        b.bits(0, 2)
        b.ue(sliceGroups - 1)
        // A slice-group type, so that a PPS ending after the count is a truncated one.
        if (sliceGroups > 1) b.ue(2)
        val all = byteArrayOf(0x68) + b.escaped()
        return if (bytes == null) all else all.copyOf(bytes)
    }

    private class BitWriter {
        private val bits = ArrayList<Int>()

        fun bits(v: Int, n: Int) {
            for (i in n - 1 downTo 0) bits += (v shr i) and 1
        }

        fun ue(v: Int) {
            val coded = v + 1
            val length = 32 - Integer.numberOfLeadingZeros(coded)
            bits(0, length - 1)
            bits(coded, length)
        }

        fun se(v: Int) = ue(if (v > 0) 2 * v - 1 else -2 * v)

        fun escaped(): ByteArray {
            val out = ByteArrayOutputStream()
            var zeros = 0
            for (at in bits.indices step 8) {
                var v = 0
                for (i in 0 until 8) v = (v shl 1) or (bits.getOrElse(at + i) { 0 })
                if (zeros >= 2 && v <= 3) {
                    out.write(3)
                    zeros = 0
                }
                zeros = if (v == 0) zeros + 1 else 0
                out.write(v)
            }
            return out.toByteArray()
        }
    }
}
