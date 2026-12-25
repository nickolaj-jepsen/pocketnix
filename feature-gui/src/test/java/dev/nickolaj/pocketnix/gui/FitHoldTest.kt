package dev.nickolaj.pocketnix.gui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FitHoldTest {
    private val hold = FitHold()
    private val phone = FitHold.Basis(1008, 2000, 2.625f)
    private val settled = FitHold.SETTLE_MS

    @Test
    fun aNewViewOrPresetIsFittedAtOnce() {
        assertEquals(2.4f, hold.scale(phone, 2.4f, 0), 0f)
        assertEquals(2.6f, hold.scale(phone.copy(width = 1100), 2.6f, 1), 0f)
        assertEquals(1.3f, hold.scale(phone.copy(preferred = 1.3125f), 1.3f, 2), 0f)
    }

    @Test
    fun aLowerFitWaitsUntilItHeld() {
        hold.scale(phone, 2.4f, 0)
        assertEquals(2.4f, hold.scale(phone, 2.3f, 10), 0f)
        assertEquals(settled, hold.wait(10))
        assertEquals(2.3f, hold.scale(phone, 2.3f, 10 + settled), 0f)
        assertEquals(null, hold.wait(10 + settled))
    }

    @Test
    fun aFitThatPassesIsNotTaken() {
        hold.scale(phone, 2.4f, 0)
        hold.scale(phone, 2.1f, 10)
        hold.scale(phone, 2.4f, 50)
        assertEquals(null, hold.wait(50))
        // Asked for again, it waits from the start.
        assertEquals(2.4f, hold.scale(phone, 2.1f, 10 + settled), 0f)
    }

    @Test
    fun aSlightlyHigherFitIsLeft() {
        hold.scale(phone, 2.3f, 0)
        hold.scale(phone, 2.4f, 10)
        assertEquals(2.3f, hold.scale(phone, 2.4f, 10 + settled), 0f)
        assertEquals(null, hold.wait(10 + settled))
    }

    @Test
    fun aClientThatChasesTheScaleGetsAFewScalesAndNotEndless() {
        // Its minimum is the wider the higher its scale, and the other way round after that: no scale suits it.
        var scale = hold.scale(phone, 2.4f, 0)
        val given = mutableListOf(scale)
        for (step in 1..200) {
            val asked = if (scale > 2.2f) 1.5f + step % 2 * 0.1f else 2.6f
            val now = step * settled / 2
            scale = hold.scale(phone, asked, now)
            if (scale != given.last()) given += scale
        }
        for (step in 201..400) {
            scale = hold.scale(phone, if (scale > 2.2f) 1.5f else 2.6f, step * settled)
            if (scale != given.last()) given += scale
        }
        assertTrue("$given", given.size <= 4)
    }

    @Test
    fun aMinimumThatFollowsTheContentGetsItsScaleBackEachTime() {
        hold.scale(phone, 2.6f, 0)
        for (visit in 1..3) {
            val at = visit * 10 * FitHold.CHASE_MS
            hold.scale(phone, 1.7f, at)
            assertEquals(1.7f, hold.scale(phone, 1.7f, at + settled), 0f)
            hold.scale(phone, 2.6f, at + 2 * settled)
            assertEquals(2.6f, hold.scale(phone, 2.6f, at + 3 * settled), 0f)
        }
    }

    @Test
    fun aClientThatAnswersARaiseWithALargerMinimumGetsNoOther() {
        hold.scale(phone, 1.5f, 0)
        hold.scale(phone, 2.5f, 10)
        assertEquals(2.5f, hold.scale(phone, 2.5f, 10 + settled), 0f)
        hold.scale(phone, 1.5f, 1000)
        hold.scale(phone, 1.5f, 1000 + settled)
        hold.scale(phone, 2.5f, 20_000)
        assertEquals(1.5f, hold.scale(phone, 2.5f, 20_000 + settled), 0f)
    }
}
