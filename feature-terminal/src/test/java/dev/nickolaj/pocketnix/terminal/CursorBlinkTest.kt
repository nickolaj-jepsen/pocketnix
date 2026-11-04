package dev.nickolaj.pocketnix.terminal

import dev.nickolaj.pocketnix.terminal.ghostty.CursorBlink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CursorBlinkTest {
    private var pending = 0
    private var time = 0L
    private val blink = CursorBlink(schedule = { pending++ }, cancel = { pending = 0 }, now = { time })

    private fun tick() {
        pending--
        blink.tick()
    }

    @Test
    fun itTakesNoTimeUntilWanted() {
        assertEquals(0, pending)
        assertTrue(blink.visible)
    }

    @Test
    fun eachTickTurnsItOverAndAsksForTheNext() {
        blink.update(true)
        assertEquals(1, pending)
        assertTrue("it starts showing", blink.visible)
        tick()
        assertFalse(blink.visible)
        assertEquals(1, pending)
        tick()
        assertTrue(blink.visible)
        assertEquals(1, pending)
    }

    @Test
    fun whenNoLongerWantedItStopsWithTheCursorShowing() {
        blink.update(true)
        tick()
        assertFalse(blink.visible)
        blink.update(false)
        assertTrue(blink.visible)
        assertEquals("no time asked for", 0, pending)
    }

    @Test
    fun wantingItTwiceDoesntStartASecondClock() {
        blink.update(true)
        blink.update(true)
        assertEquals(1, pending)
    }

    @Test
    fun aTickAfterItStoppedDoesNothing() {
        blink.update(true)
        blink.update(false)
        blink.tick()
        assertTrue(blink.visible)
        assertEquals(0, pending)
    }

    @Test
    fun outputBringsTheCursorBackAndStartsItsTimeOver() {
        blink.update(true)
        tick()
        assertFalse(blink.visible)
        blink.outputArrived()
        assertTrue(blink.visible)
        assertEquals("one clock still", 1, pending)
    }

    @Test
    fun steadyOutputCantHoldTheBlinkOffForever() {
        blink.update(true)
        blink.outputArrived()
        tick()
        time += CursorBlink.RESET_MS
        blink.outputArrived()
        assertFalse("too soon after the last", blink.visible)
        time += 1
        blink.outputArrived()
        assertTrue(blink.visible)
    }

    @Test
    fun outputDoesNothingWhileItIsntWanted() {
        blink.outputArrived()
        assertEquals(0, pending)
    }
}
