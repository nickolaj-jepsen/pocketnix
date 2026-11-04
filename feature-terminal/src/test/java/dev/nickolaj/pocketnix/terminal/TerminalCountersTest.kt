package dev.nickolaj.pocketnix.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalCountersTest {
    @Test
    fun appendsAddUpAndTheLastOnesEndStays() {
        val c = TerminalCounters()
        c.appended(100, 1_000, 1_500)
        c.appended(20, 2_000, 2_100)
        assertEquals(120L, c.bytesAppended)
        assertEquals(2L, c.appends)
        assertEquals(600L, c.appendNs)
        assertEquals(2_100L, c.lastAppendAtNs)
    }

    @Test
    fun aDrawCountsTheTimeSinceItsStart() {
        val c = TerminalCounters()
        c.drew(System.nanoTime() - 5_000_000)
        assertEquals(1L, c.draws)
        assertTrue(c.drawNs >= 5_000_000)
    }
}
