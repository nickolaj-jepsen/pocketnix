package dev.nickolaj.pocketnix.gui

import dev.nickolaj.pocketnix.gui.H264Forge.AUD
import dev.nickolaj.pocketnix.gui.H264Forge.IDR
import dev.nickolaj.pocketnix.gui.H264Forge.PPS
import dev.nickolaj.pocketnix.gui.H264Forge.SEI
import dev.nickolaj.pocketnix.gui.H264Forge.SLICE
import dev.nickolaj.pocketnix.gui.H264Forge.sps
import dev.nickolaj.pocketnix.gui.H264Forge.unit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** docs/gui-protocol.md's "Checking a unit": what a guest could forge, refused before a decoder sees it. */
class H264UnitTest {
    private val goodSps = sps(1122, 504)

    private fun key(vararg nals: ByteArray, width: Int = 1122, height: Int = 504) = H264Unit.problem(unit(*nals), true, width, height)

    private fun delta(vararg nals: ByteArray) = H264Unit.problem(unit(*nals), false, 1122, 504)

    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun whatX264MakesPasses() {
        // ffmpeg's libx264 at 1122x504, ultrafast and zerolatency, as the bridge sets it.
        val sps = hex("6742c01fda011c1078897016a0c0c0c8000003000800000301e478c19500")
        val pps = hex("68ce06f2")
        assertNull(key(sps, pps, SEI, IDR))
        assertEquals("an SPS of 1122x504 for 1120x504", key(sps, pps, IDR, width = 1120))
    }

    @Test
    fun aKeyframeHoldsAnSpsAPpsAndIdrSlices() {
        assertNull(key(goodSps, PPS, IDR))
        assertNull(key(AUD, goodSps, PPS, SEI, IDR, IDR))
    }

    @Test
    fun aFourAndAThreeByteStartCodeAreTheSame() {
        val threes = byteArrayOf(0, 0, 1) + SLICE + byteArrayOf(0, 0, 1) + SLICE
        assertNull(H264Unit.problem(threes, false, 16, 16))
    }

    @Test
    fun otherUnitsHoldSlices() {
        assertNull(delta(SLICE))
        assertNull(delta(AUD, SEI, SLICE, SLICE))
        assertNotNull(delta(SEI))
    }

    @Test
    fun anSpsWithScalingListsIsReadPastThem() {
        assertNull(key(sps(1122, 504, scalingLists = true), PPS, IDR))
    }

    /** The forged SPSes a decoder must not see. */
    @Test
    fun forgedSpsesAreRefused() {
        val forged = mapOf(
            "a wrong size" to sps(1920, 1080),
            "a wrong width alone" to sps(1124, 504),
            "a wrong height alone" to sps(1122, 506),
            "a large coded size cropped small" to sps(1122, 504, extraMbs = 256),
            "16 pixels cropped, past the most" to sps(1122, 504, extraMbs = 1),
            "4:4:4" to sps(1122, 504, chroma = 3),
            "4:2:2" to sps(1122, 504, chroma = 2),
            "monochrome" to sps(1122, 504, chroma = 0),
            "10-bit luma" to sps(1122, 504, lumaDepth = 10),
            "10-bit chroma" to sps(1122, 504, chromaDepth = 10),
            "interlaced" to sps(1122, 504, frameMbsOnly = false),
            "a left crop" to sps(1122, 504, cropLeft = 2),
            "a top crop" to sps(1122, 504, cropTop = 2),
            "ending early" to goodSps.copyOf(6),
            "16 reference frames" to sps(1122, 504, refs = 16),
            "a level above the highest" to sps(1122, 504, level = 63)
        )
        for ((name, s) in forged) assertNotNull(name, key(s, PPS, IDR))
    }

    @Test
    fun aPpsWithSliceGroupsOrWithoutItsFieldsIsRefused() {
        assertNull(key(goodSps, H264Forge.pps(sliceGroups = 1), IDR))
        assertContains("slice groups", key(goodSps, H264Forge.pps(sliceGroups = 2), IDR))
        assertContains("PPS", key(goodSps, byteArrayOf(0x68), IDR))
        assertContains("PPS", key(goodSps, H264Forge.pps(sliceGroups = 1, bytes = 1), IDR))
    }

    @Test
    fun aUnitHoldsFewNalUnits() {
        assertNull(delta(*Array(16) { SLICE }))
        assertNotNull(delta(*Array(17) { SLICE }))
    }

    @Test
    fun onlyTheProfilesX264MakesPass() {
        for (p in listOf(66, 77, 100)) assertNull("profile $p", key(sps(1122, 504, profile = p), PPS, IDR))
        for (p in listOf(0, 88, 255)) assertContains("profile $p", "profile_idc", key(sps(1122, 504, profile = p), PPS, IDR))
    }

    @Test
    fun aPocCycleIsAtMostH264s() {
        assertNull(key(sps(1122, 504, pocCycle = 255), PPS, IDR))
        assertContains("pic_order_cnt", key(sps(1122, 504, pocCycle = 256), PPS, IDR))
    }

    @Test
    fun aLongParameterSetIsRefusedUnread() {
        // Trailing bytes the reader never gets to: only the length can refuse these.
        assertContains("SPS", key(goodSps + ByteArray(2000) { 0x55 }, PPS, IDR))
        assertContains("PPS", key(goodSps, PPS + ByteArray(2000) { 0x55 }, IDR))
    }

    private fun assertContains(token: String, problem: String?) = assertContains(token, token, problem)

    private fun assertContains(what: String, token: String, problem: String?) = assertTrue("$what: $problem", problem?.contains(token) == true)

    @Test
    fun aHugeExpGolombIsNoSize() {
        val allZeros = byteArrayOf(0x67, 66, 0, 31) + ByteArray(40) { 0x55 } + ByteArray(1)
        assertNotNull(key(allZeros, PPS, IDR))
    }

    @Test
    fun aParameterSetOutsideAKeyframeIsRefused() {
        assertNotNull("an SPS", delta(goodSps, SLICE))
        assertNotNull("a PPS", delta(PPS, SLICE))
        assertNotNull("an IDR slice", delta(IDR))
    }

    @Test
    fun aKeyframeMissingAnythingIsRefused() {
        assertNotNull("no SPS", key(PPS, IDR))
        assertNotNull("no PPS", key(goodSps, IDR))
        assertNotNull("no slice", key(goodSps, PPS))
        assertNotNull("two SPSes", key(goodSps, goodSps, PPS, IDR))
        assertNotNull("two PPSes", key(goodSps, PPS, PPS, IDR))
        assertNotNull("a slice that isn't IDR", key(goodSps, PPS, IDR, SLICE))
        assertNotNull("out of order", key(PPS, goodSps, IDR))
        assertNotNull("a second SPS late", key(goodSps, PPS, IDR, goodSps))
    }

    @Test
    fun otherNalTypesAreRefused() {
        for (type in listOf(2, 3, 4, 10, 11, 12, 13, 14, 15, 19, 20, 21, 31)) {
            assertNotNull("type $type", delta(byteArrayOf(type.toByte(), 1), SLICE))
        }
    }

    @Test
    fun aForbiddenBitIsRefused() {
        assertNotNull(delta(byteArrayOf(0xc1.toByte(), 1)))
    }

    @Test
    fun notAnnexBIsRefused() {
        assertNotNull(H264Unit.problem(byteArrayOf(1, 2, 3, 4, 5), false, 16, 16))
        assertNotNull("junk before the first start code", H264Unit.problem(byteArrayOf(9) + unit(SLICE), false, 16, 16))
        assertNotNull("no NAL after its start code", H264Unit.problem(byteArrayOf(0, 0, 1), false, 16, 16))
    }

    @Test
    fun emulationPreventionIsUndoneBeforeReading() {
        // Level 0 and this id write 00 00 01 into the SPS, which needs an escape byte.
        val escaped = sps(1122, 504, level = 0, spsId = 127)
        assertEquals(3.toByte(), escaped[4])
        assertNull(key(escaped, PPS, IDR))
    }

    @Test
    fun manySizesReadBack() {
        for ((w, h) in listOf(16 to 16, 2 to 2, 4096 to 2160, 1496 to 672, 2244 to 1008)) {
            assertNull("${w}x$h", key(sps(w, h), PPS, IDR, width = w, height = h))
        }
    }

    /** No crop to read past: only frame_mbs_only itself can tell it from a progressive SPS of this size. */
    @Test
    fun aCoincidingInterlacedSizeIsRefused() {
        assertNotNull(key(sps(1120, 512, frameMbsOnly = false, direct8x8 = false), PPS, IDR, width = 1120, height = 512))
    }
}
