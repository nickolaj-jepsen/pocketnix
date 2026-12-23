package dev.nickolaj.pocketnix.gui

import android.graphics.Bitmap
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StillTest {
    private val state = GuiState().apply { hello(GuiMessage.Hello(2, "test", "i-1")) }
    private var seq = 0

    init {
        state.toplevel(GuiMessage.Toplevel(WINDOW, 0, "", "", 4, 2, 0, 0, 0, 0, ""))
    }

    /** Commits a surface, of [width] × [height] pixels unless it's shown otherwise. */
    private fun surface(
        id: Int,
        width: Int,
        height: Int,
        x: Int = 0,
        y: Int = 0,
        z: Int = 0,
        dst: Pair<Int, Int> = width to height,
        src: List<Int> = listOf(0, 0, width, height),
        transform: Int = 0,
        format: Int = GuiWire.FORMAT_RGBA8888
    ) {
        state.surface(GuiMessage.Surface(id, WINDOW, "toplevel", 0))
        val c = Commit(
            GuiWire.FLAG_BUFFER or GuiWire.FLAG_FULL, id, WINDOW, ++seq, z, format, GuiWire.ENCODING_RAW, transform, x, y, dst.first, dst.second, width, height,
            src[0], src[1], src[2], src[3], 0, intArrayOf(0, 0, width, height), ByteArray(width * height * 4), 0
        )
        state.apply(GuiMessage.Group(listOf(c)))
    }

    private fun still(scale: Float = 1f) = Still.of(4, 2, state.surfaces.values, scale)

    private fun layer(scale: Float = 1f) = checkNotNull(still(scale)) { "no still" }.layers.single()

    /** Where the still has the point ([x], [y]) of the buffer. */
    private fun Still.Layer.puts(x: Float, y: Float) = place.let { m -> (m[0] * x + m[1] * y + m[2]) to (m[3] * x + m[4] * y + m[5]) }

    @Test
    fun aStillIsTheWindowAtItsScale() {
        surface(1, 4, 2)
        val s = checkNotNull(still(0.5f))
        assertEquals(2 to 1, s.width to s.height)
        val l = s.layers.single()
        assertEquals(listOf(0, 0, 4, 2), l.part)
        assertEquals(0f to 0f, l.puts(0f, 0f))
        assertEquals(2f to 1f, l.puts(4f, 2f))
    }

    @Test
    fun surfacesStackByTheirOrder() {
        surface(1, 1, 1, z = 2)
        surface(2, 2, 1, z = 0)
        surface(3, 3, 1, z = 1)
        assertEquals(listOf(2, 3, 1), checkNotNull(still()).layers.map { it.width })
    }

    @Test
    fun onlyAFormatWithoutAlphaIsOpaque() {
        surface(1, 4, 2)
        surface(2, 4, 2, z = 1, format = GuiWire.FORMAT_RGBX8888)
        assertEquals(listOf(false, true), checkNotNull(still()).layers.map { it.opaque })
    }

    @Test
    fun aSurfacesPlaceScalesWithTheWindow() {
        surface(1, 4, 2, x = -2, y = 1)
        assertEquals(-1f to 0.5f, layer(0.5f).puts(0f, 0f))
        assertEquals(1f to 1.5f, layer(0.5f).puts(4f, 2f))
    }

    @Test
    fun aViewportShowsItsPartScaled() {
        surface(1, 4, 1, dst = 4 to 2, src = listOf(2, 0, 1, 1))
        val l = layer()
        assertEquals(listOf(2, 0, 3, 1), l.part)
        assertEquals(0f to 0f, l.puts(2f, 0f))
        assertEquals(4f to 2f, l.puts(3f, 1f))
    }

    @Test
    fun aViewportPastTheBufferShowsWhatThereIs() {
        surface(1, 4, 2, dst = 4 to 2, src = listOf(2, 0, 4, 2))
        val l = layer()
        assertEquals(listOf(2, 0, 4, 2), l.part)
        assertEquals(2f to 2f, l.puts(4f, 2f))
    }

    @Test
    fun aTurnedBuffersViewportIsInUprightPixels() {
        surface(1, 2, 4, dst = 2 to 1, src = listOf(1, 0, 2, 1), transform = 1)
        val l = layer()
        assertEquals(listOf(0, 1, 1, 3), l.part)
        assertEquals("the upright picture's second pixel", 0.5f to 0.5f, l.puts(0.5f, 2.5f))
    }

    /** Where a 4 × 2 buffer's top left and top right pixels are once each `wl_output.transform` is undone. */
    @Test
    fun everyTransformIsUndone() {
        val upright = listOf(
            (0.5f to 0.5f) to (3.5f to 0.5f),
            (1.5f to 0.5f) to (1.5f to 3.5f),
            (3.5f to 1.5f) to (0.5f to 1.5f),
            (0.5f to 3.5f) to (0.5f to 0.5f),
            (3.5f to 0.5f) to (0.5f to 0.5f),
            (0.5f to 0.5f) to (0.5f to 3.5f),
            (0.5f to 1.5f) to (3.5f to 1.5f),
            (1.5f to 3.5f) to (1.5f to 0.5f)
        )
        for ((transform, at) in upright.withIndex()) {
            surface(1, 4, 2, transform = transform, dst = 0 to 0, src = listOf(0, 0, 0, 0))
            val l = layer()
            assertEquals("transform $transform", at, l.puts(0.5f, 0.5f) to l.puts(3.5f, 0.5f))
            assertEquals("transform $transform", listOf(0, 0, 4, 2), l.part)
        }
    }

    @Test
    fun aWindowWithASurfaceInVideoHasNone() {
        surface(1, 4, 2)
        state.surface(GuiMessage.Surface(2, WINDOW, "subsurface", 1))
        val unit = Commit(
            GuiWire.FLAG_BUFFER or GuiWire.FLAG_FULL, 2, WINDOW, ++seq, 1, GuiWire.FORMAT_RGBX8888, GuiWire.ENCODING_VIDEO, 0, 0, 0, 2, 2, 2, 2,
            0, 0, 2, 2, 0, intArrayOf(0, 0, 2, 2), ByteArray(0), 0
        )
        state.apply(GuiMessage.Group(listOf(unit)))
        assertNull(still())
    }

    @Test
    fun aStillCopiesEachSurfaceOnceAndMakesNoOtherBitmap() {
        surface(1, 4, 2)
        surface(2, 2, 1, z = 1)
        val stills = CountingStills()
        checkNotNull(still(0.5f)).draw(stills::canvas)
        assertEquals(listOf(2 to 1), stills.pictures)
        assertEquals(listOf(32, 8), stills.copies)
    }

    @Test
    fun aWindowThatNeverDrewHasNone() {
        assertNull(still())
    }

    private companion object {
        const val WINDOW = 7
    }
}

/** Stands in for Android's canvases, and counts what each still costs. */
internal class CountingStills {
    /** The size of each picture. */
    val pictures = CopyOnWriteArrayList<Pair<Int, Int>>()

    /** The bytes copied for each surface drawn, into a bitmap of its own. */
    val copies = CopyOnWriteArrayList<Int>()

    /** Runs as a surface is drawn. */
    @Volatile var drawing: (Still.Layer) -> Unit = {}

    fun canvas(width: Int, height: Int): StillCanvas {
        pictures += width to height
        return object : StillCanvas {
            override fun draw(l: Still.Layer) {
                copies += l.pixels.size
                drawing(l)
            }

            override fun picture(): Bitmap? = null
        }
    }
}
