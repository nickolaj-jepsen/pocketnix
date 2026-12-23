package dev.nickolaj.pocketnix.gui

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test

/** What becomes of a surface's pixels while they're on loan. */
class SurfaceContentTest {
    private val first = bytes(1, 1)
    private val content = SurfaceContent().apply { apply(commit(first)) }

    /** A row whose last pixel is all [last], and the others [rest]. */
    private fun bytes(rest: Int, last: Int) = ByteArray(SIZE) { (if (it < SIZE - 4) rest else last).toByte() }

    /** A commit of the whole row, or of its last pixel alone. */
    private fun commit(data: ByteArray, whole: Boolean = true) = Commit(
        GuiWire.FLAG_BUFFER or (if (whole) GuiWire.FLAG_FULL else 0), 1, 1, 1, 0, GuiWire.FORMAT_RGBA8888, GuiWire.ENCODING_RAW, 0, 0, 0, WIDTH, 1, WIDTH, 1,
        0, 0, WIDTH, 1, 0, if (whole) intArrayOf(0, 0, WIDTH, 1) else intArrayOf(WIDTH - 1, 0, 1, 1), data, 0
    )

    private fun patch(value: Int) = content.apply(commit(ByteArray(4) { value.toByte() }, whole = false))

    @Test
    fun aPartialCommitLeavesPixelsOnLoanAsTheyWere() {
        val lent = checkNotNull(content.lend())
        patch(2)
        patch(3)
        assertArrayEquals(bytes(1, 1), lent)
        assertArrayEquals(bytes(1, 3), content.pixels)
    }

    @Test
    fun aFullCommitLeavesPixelsOnLoanToTheirBorrower() {
        val lent = checkNotNull(content.lend())
        content.apply(commit(bytes(2, 2)))
        assertNotSame(lent, SpareArrays.take(SIZE))
        content.giveBack(lent)
        assertSame("theirs no more", lent, SpareArrays.take(SIZE))
    }

    @Test
    fun pixelsGivenBackArePatchedInPlace() {
        content.giveBack(checkNotNull(content.lend()))
        patch(2)
        assertSame(first, content.pixels)
        assertArrayEquals(bytes(1, 2), first)
    }

    private companion object {
        // A size no other test's surfaces have, as they share the spare arrays.
        const val WIDTH = 17
        const val SIZE = WIDTH * 4
    }
}
