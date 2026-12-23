package dev.nickolaj.pocketnix.gui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StillTest {
    private val state = GuiState().apply { hello(GuiMessage.Hello(2, "test", "i-1")) }
    private var seq = 0

    init {
        state.toplevel(GuiMessage.Toplevel(WINDOW, 0, "", "", 4, 2, 0, 0, 0, 0, ""))
    }

    /** Commits a surface of the greys [px]. */
    private fun surface(
        id: Int,
        width: Int,
        height: Int,
        px: List<Int>,
        x: Int = 0,
        y: Int = 0,
        z: Int = 0,
        dst: Pair<Int, Int> = width to height,
        src: List<Int> = listOf(0, 0, width, height),
        transform: Int = 0,
        alpha: Int = 255,
        format: Int = GuiWire.FORMAT_RGBA8888
    ) {
        val data = ByteArray(width * height * 4) { i -> (if (i % 4 == 3) alpha else px[i / 4]).toByte() }
        state.surface(GuiMessage.Surface(id, WINDOW, "toplevel", 0))
        val c = Commit(
            GuiWire.FLAG_BUFFER or GuiWire.FLAG_FULL, id, WINDOW, ++seq, z, format, GuiWire.ENCODING_RAW, transform, x, y, dst.first, dst.second, width, height,
            src[0], src[1], src[2], src[3], 0, intArrayOf(0, 0, width, height), data, 0
        )
        state.apply(GuiMessage.Group(listOf(c)))
    }

    private fun still(scale: Float = 1f) = Still.of(4, 2, state.surfaces.values, scale)

    /** The red of each pixel, row by row; every pixel is opaque. */
    private fun reds(s: Still?): List<List<Int>> {
        val p = checkNotNull(s) { "no still" }.pixels
        assertEquals(setOf(255), (3 until p.size step 4).map { p[it].toInt() and 0xff }.toSet())
        return (0 until s.height).map { y -> (0 until s.width).map { x -> p[(y * s.width + x) * 4].toInt() and 0xff } }
    }

    @Test
    fun atHalfScaleEachPixelIsTheMeanOfFour() {
        surface(1, 4, 2, listOf(0, 100, 200, 200, 100, 200, 40, 40))
        assertEquals(listOf(listOf(100, 120)), reds(still(0.5f)))
    }

    @Test
    fun surfacesStackByTheirOrder() {
        surface(1, 1, 1, listOf(50), x = 1, z = 1)
        surface(2, 4, 2, List(8) { 10 }, z = 0)
        assertEquals(listOf(listOf(10, 50, 10, 10), listOf(10, 10, 10, 10)), reds(still()))
    }

    @Test
    fun aTranslucentSurfaceLetsTheOneUnderItThrough() {
        surface(1, 4, 2, List(8) { 100 })
        surface(2, 4, 2, List(8) { 30 }, z = 1, alpha = 51)
        // 30 of its own and four fifths of the 100 under it.
        assertEquals(110, reds(still())[0][0])
    }

    @Test
    fun anOpaqueFormatsFourthByteIsNoAlpha() {
        surface(1, 4, 2, List(8) { 100 })
        surface(2, 4, 2, List(8) { 20 }, z = 1, alpha = 0, format = GuiWire.FORMAT_RGBX8888)
        assertEquals(20, reds(still())[0][0])
    }

    @Test
    fun whatNoSurfaceCoversIsBlack() {
        surface(1, 1, 1, listOf(50), x = 3, y = 1)
        assertEquals(listOf(listOf(0, 0, 0, 0), listOf(0, 0, 0, 50)), reds(still()))
    }

    @Test
    fun aSurfacePastTheWindowsEdgeIsCutOff() {
        surface(1, 4, 2, listOf(1, 2, 3, 4, 5, 6, 7, 8), x = -2, y = 1)
        assertEquals(listOf(listOf(0, 0, 0, 0), listOf(3, 4, 0, 0)), reds(still()))
    }

    @Test
    fun aViewportShowsItsPartScaled() {
        surface(1, 4, 1, listOf(10, 20, 30, 40), dst = 4 to 2, src = listOf(2, 0, 1, 1))
        assertEquals(listOf(listOf(30, 30, 30, 30), listOf(30, 30, 30, 30)), reds(still()))
    }

    @Test
    fun aRotatedBufferIsTurnedUpright() {
        // wl_output.transform 1: what the client drew was turned 90 degrees counter-clockwise.
        surface(1, 2, 4, listOf(4, 8, 3, 7, 2, 6, 1, 5), dst = 4 to 2, src = listOf(0, 0, 4, 2), transform = 1)
        assertEquals(listOf(listOf(1, 2, 3, 4), listOf(5, 6, 7, 8)), reds(still()))
    }

    @Test
    fun aMirroredBufferIsMirroredBack() {
        surface(1, 4, 2, listOf(4, 3, 2, 1, 8, 7, 6, 5), transform = 4)
        assertEquals(listOf(listOf(1, 2, 3, 4), listOf(5, 6, 7, 8)), reds(still()))
    }

    @Test
    fun aWindowWithASurfaceInVideoHasNone() {
        surface(1, 4, 2, List(8) { 10 })
        state.surface(GuiMessage.Surface(2, WINDOW, "subsurface", 1))
        val unit = Commit(
            GuiWire.FLAG_BUFFER or GuiWire.FLAG_FULL, 2, WINDOW, ++seq, 1, GuiWire.FORMAT_RGBX8888, GuiWire.ENCODING_VIDEO, 0, 0, 0, 2, 2, 2, 2,
            0, 0, 2, 2, 0, intArrayOf(0, 0, 2, 2), ByteArray(0), 0
        )
        state.apply(GuiMessage.Group(listOf(unit)))
        assertNull(still())
    }

    @Test
    fun aWindowThatNeverDrewHasNone() {
        assertNull(still())
    }

    private companion object {
        const val WINDOW = 7
    }
}
