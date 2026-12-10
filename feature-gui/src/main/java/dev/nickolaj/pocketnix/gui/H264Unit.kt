package dev.nickolaj.pocketnix.gui

import java.io.ByteArrayOutputStream

/**
 * The check an H.264 access unit from the guest passes before it reaches a
 * hardware decoder: docs/gui-protocol.md's "Checking a unit", which
 * docs/video-protocol.md's units follow too. It narrows what a guest can feed
 * a decoder, and slice data still gets through unread.
 */
internal object H264Unit {
    /**
     * What's wrong with Annex B [unit], or null if it passes. A [keyframe]
     * holds one SPS, then one PPS, then IDR slices, and its SPS must crop to
     * [width] × [height]; any other unit holds slices that aren't IDR, and no
     * SPS or PPS.
     */
    fun problem(unit: ByteArray, keyframe: Boolean, width: Int, height: Int): String? {
        val nals = nals(unit) ?: return "not Annex B, or more than $MAX_NALS NAL units"
        if (nals.isEmpty()) return "no NAL units"
        var sps = 0
        var pps = 0
        var idr = 0
        var slices = 0
        for (n in nals) {
            if (n.start >= n.end) return "an empty NAL unit"
            val header = unit[n.start].toInt() and 0xff
            if (header and FORBIDDEN_BIT != 0) return "a NAL unit with its forbidden bit set"
            when (val type = header and TYPE_MASK) {
                NAL_SLICE -> slices++

                NAL_IDR -> {
                    if (sps == 0 || pps == 0) return "an IDR slice before its SPS and PPS"
                    idr++
                }

                NAL_SPS -> {
                    if (!keyframe) return "an SPS outside a keyframe"
                    if (++sps > 1) return "a second SPS"
                    if (pps > 0 || idr > 0) return "an SPS out of order"
                    if (n.end - n.start > MAX_PARAMETER_SET) return "an SPS of ${n.end - n.start} bytes"
                    Sps.problem(unit, n.start + 1, n.end, width, height)?.let { return it }
                }

                NAL_PPS -> {
                    if (!keyframe) return "a PPS outside a keyframe"
                    if (sps == 0) return "a PPS before its SPS"
                    if (++pps > 1) return "a second PPS"
                    if (idr > 0) return "a PPS out of order"
                    if (n.end - n.start > MAX_PARAMETER_SET) return "a PPS of ${n.end - n.start} bytes"
                    Pps.problem(unit, n.start + 1, n.end)?.let { return it }
                }

                NAL_SEI, NAL_AUD -> {}

                else -> return "NAL type $type"
            }
        }
        return when {
            !keyframe && idr > 0 -> "an IDR slice outside a keyframe"
            !keyframe && slices == 0 -> "a unit without a slice"
            keyframe && slices > 0 -> "a keyframe with other slices"
            keyframe && sps == 0 -> "a keyframe without an SPS"
            keyframe && pps == 0 -> "a keyframe without a PPS"
            keyframe && idr == 0 -> "a keyframe without an IDR slice"
            else -> null
        }
    }

    private class Nal(val start: Int, val end: Int)

    /** The NAL units between [unit]'s start codes; null if anything but zeros precedes the first. */
    private fun nals(unit: ByteArray): List<Nal>? {
        val found = ArrayList<Nal>()
        var start = -1
        var i = 0
        while (i + 2 < unit.size) {
            if (found.size >= MAX_NALS) return null
            if (unit[i + 2] > 1) {
                i += 3
            } else if (unit[i] == ZERO && unit[i + 1] == ZERO && unit[i + 2] == ONE) {
                if (start >= 0) {
                    found += Nal(start, trimZeros(unit, start, i))
                } else if ((0 until i).any { unit[it] != ZERO }) {
                    return null
                }
                start = i + 3
                i += 3
            } else {
                i++
            }
        }
        if (start < 0 || found.size >= MAX_NALS) return null
        found += Nal(start, trimZeros(unit, start, unit.size))
        return found
    }

    // A four-byte start code's zero, or trailing zeros, end up behind the NAL before it.
    private fun trimZeros(unit: ByteArray, start: Int, end: Int): Int {
        var e = end
        while (e > start && unit[e - 1] == ZERO) e--
        return e
    }

    // x264 makes one slice per picture (one thread, no sliced threads: video/shim/encoder.c), so a unit is at most
    // an SPS, a PPS, an SEI and a slice; the rest is room for its SEIs and sliced threads, if they come on.
    private const val MAX_NALS = 16

    private const val ZERO: Byte = 0
    private const val ONE: Byte = 1
    private const val FORBIDDEN_BIT = 0x80
    private const val TYPE_MASK = 0x1f
    private const val NAL_SLICE = 1
    private const val NAL_IDR = 5
    private const val NAL_SEI = 6
    private const val NAL_SPS = 7
    private const val NAL_PPS = 8
    private const val NAL_AUD = 9

    // Past any real one, scaling lists included: what's read of an SPS is copied first.
    private const val MAX_PARAMETER_SET = 1024
}

/** An SPS's fields the check goes by. H.264 7.3.2.1.1. */
private object Sps {
    /** What's wrong with the SPS payload at [start] until [end] of [data], or null if it passes. */
    fun problem(data: ByteArray, start: Int, end: Int, width: Int, height: Int): String? = try {
        check(BitReader(unescaped(data, start, end)), width, height)
    } catch (_: Truncated) {
        "an SPS that ends early"
    }

    private fun check(b: BitReader, width: Int, height: Int): String? {
        val profile = b.bits(8)
        if (profile !in PROFILES) return "an SPS of profile_idc $profile"
        b.bits(8)
        val level = b.bits(8)
        if (level > MAX_LEVEL) return "an SPS of level_idc $level"
        b.ue()
        if (profile == HIGH) {
            val chroma = b.ue()
            if (chroma != CHROMA_420) return "an SPS with chroma_format_idc $chroma"
            val luma = b.ue()
            val chromaDepth = b.ue()
            if (luma != 0L || chromaDepth != 0L) return "an SPS of ${luma + 8} and ${chromaDepth + 8} bits"
            b.bits(1)
            if (b.bits(1) == 1L) skipScalingLists(b)
        }
        b.ue()
        when (b.ue()) {
            0L -> b.ue()

            1L -> {
                b.bits(1)
                b.se()
                b.se()
                val cycle = b.ue()
                if (cycle > MAX_POC_CYCLE) return "an SPS with $cycle frames in its pic_order_cnt cycle"
                var i = 0L
                while (i < cycle) {
                    b.se()
                    i++
                }
            }
        }
        val refs = b.ue()
        if (refs > MAX_REF_FRAMES) return "an SPS with $refs reference frames"
        b.bits(1)
        val codedWidth = (b.ue() + 1) * MB
        val mapUnits = b.ue() + 1
        if (b.bits(1) != 1L) return "an SPS that isn't frame_mbs_only"
        val codedHeight = mapUnits * MB
        b.bits(1)
        var left = 0L
        var right = 0L
        var top = 0L
        var bottom = 0L
        if (b.bits(1) == 1L) {
            left = b.ue() * CROP_UNIT
            right = b.ue() * CROP_UNIT
            top = b.ue() * CROP_UNIT
            bottom = b.ue() * CROP_UNIT
        }
        if (left != 0L || top != 0L) return "an SPS cropped from its left or top"
        if (right > MAX_CROP || bottom > MAX_CROP) return "an SPS cropped by more than $MAX_CROP pixels"
        val w = codedWidth - right
        val h = codedHeight - bottom
        return if (w == width.toLong() && h == height.toLong()) null else "an SPS of ${w}x$h for ${width}x$height"
    }

    private fun skipScalingLists(b: BitReader) {
        for (list in 0 until SCALING_LISTS) {
            if (b.bits(1) == 0L) continue
            val size = if (list < SMALL_SCALING_LISTS) 16 else 64
            var last = 8L
            var next = 8L
            for (j in 0 until size) {
                if (next != 0L) next = (last + b.se() + 256) % 256
                if (next != 0L) last = next
            }
        }
    }

    /** The payload without its emulation prevention bytes. */
    fun unescaped(data: ByteArray, start: Int, end: Int): ByteArray {
        val out = ByteArrayOutputStream(end - start)
        var zeros = 0
        for (i in start until end) {
            val v = data[i].toInt()
            if (zeros >= 2 && v == 3) {
                zeros = 0
                continue
            }
            zeros = if (v == 0) zeros + 1 else 0
            out.write(v)
        }
        return out.toByteArray()
    }

    class Truncated : Exception()

    class BitReader(private val bytes: ByteArray) {
        private var at = 0L

        fun bits(n: Int): Long {
            var v = 0L
            repeat(n) {
                val i = (at / 8).toInt()
                if (i >= bytes.size) throw Truncated()
                v = (v shl 1) or ((bytes[i].toInt() shr (7 - (at % 8).toInt())) and 1).toLong()
                at++
            }
            return v
        }

        fun ue(): Long {
            var zeros = 0
            while (bits(1) == 0L) {
                if (++zeros > MAX_UE_ZEROS) throw Truncated()
            }
            return (1L shl zeros) - 1 + bits(zeros)
        }

        fun se(): Long {
            val k = ue()
            return if (k % 2 == 1L) (k + 1) / 2 else -k / 2
        }
    }

    // Baseline, Main and High: what x264 makes of 8-bit 4:2:0, at any preset. High's SPS says its chroma format and
    // depth; the others are 4:2:0 at 8 bits by definition.
    private const val HIGH = 100L
    private val PROFILES = setOf(66L, 77L, HIGH)

    // The most H.264 defines (6.2, level 6.2): x264 picks the smallest level a picture size and rate need, and the
    // largest the protocol admits fits it. A decoder sizes its picture buffer by level.
    private const val MAX_LEVEL = 62L

    // What x264's ultrafast preset makes (one reference frame, no B-frames), as video/shim/encoder.c leaves it; a
    // decoder's picture buffer grows with it, up to 16.
    private const val MAX_REF_FRAMES = 1L

    // H.264's own bound on num_ref_frames_in_pic_order_cnt_cycle.
    private const val MAX_POC_CYCLE = 255L
    private const val CHROMA_420 = 1L
    private const val MB = 16L

    // 4:2:0 and frame_mbs_only: crop offsets count twos.
    private const val CROP_UNIT = 2L
    private const val MAX_CROP = 15L
    private const val SCALING_LISTS = 8
    private const val SMALL_SCALING_LISTS = 6
    private const val MAX_UE_ZEROS = 32
}

/** A PPS's first fields. H.264 7.3.2.2. */
private object Pps {
    /** What's wrong with the PPS payload at [start] until [end] of [data], or null if it passes. */
    fun problem(data: ByteArray, start: Int, end: Int): String? = try {
        val b = Sps.BitReader(Sps.unescaped(data, start, end))
        b.ue()
        b.ue()
        b.bits(1)
        b.bits(1)
        val groups = b.ue()
        if (groups != 0L) "a PPS with ${groups + 1} slice groups" else null
    } catch (_: Sps.Truncated) {
        "a PPS that ends early"
    }
}
