package dev.nickolaj.pocketnix.gui

import org.junit.Assert.assertEquals
import org.junit.Test

class SettledTest {
    private val timer = ManualTimer()
    private val applied = ArrayList<Int>()
    private val settled = Settled(0, delayMs = 100, timer) { applied += it }

    @Test
    fun aValueThatStandsIsAppliedOnce() {
        settled.told(36)
        timer.advance(99)
        assertEquals(emptyList<Int>(), applied)
        timer.advance(1)
        settled.told(36)
        timer.advance(100)
        assertEquals(listOf(36), applied)
    }

    @Test
    fun aValueThatPassesIsNeverApplied() {
        settled.told(84)
        timer.advance(40)
        settled.told(0)
        timer.advance(1_000)
        assertEquals(emptyList<Int>(), applied)
    }

    @Test
    fun aValueThatMovesInStepsIsAppliedAsItStops() {
        for (px in listOf(84, 70, 50, 36)) {
            settled.told(px)
            timer.advance(40)
        }
        timer.advance(100)
        assertEquals(listOf(36), applied)
    }
}
