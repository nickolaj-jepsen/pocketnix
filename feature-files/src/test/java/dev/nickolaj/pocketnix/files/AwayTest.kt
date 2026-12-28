package dev.nickolaj.pocketnix.files

import dev.nickolaj.pocketnix.core.GuestRecord
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AwayTest {
    private val pixel = GuestRecord.Local("Pixel", "avf")
    private val laptop = GuestRecord.Remote("laptop", "laptop", GuestRecord.Transport.SSH, "laptop.lan", 22, "me", "", null)

    @Test
    fun itNamesTheHostAndTellsNobodyWithoutAVmToStartOne() {
        assertTrue(awayText(laptop).startsWith("laptop isn't connected"))
        assertFalse(awayText(laptop), "tart" in awayText(laptop))
        assertTrue("Start it" in awayText(pixel))
        assertFalse(awayText(pixel, unset = true), "tart" in awayText(pixel, unset = true))
        assertTrue(awayText(laptop, then = " and ask again").endsWith("in pocketnix and ask again."))
    }
}
