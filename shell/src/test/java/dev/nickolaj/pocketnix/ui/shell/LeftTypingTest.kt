package dev.nickolaj.pocketnix.ui.shell

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LeftTypingTest {
    private val a = Focus.On(ColumnId(1))
    private val b = Focus.On(ColumnId(2))
    private val left = LeftTyping().apply { landed(a) }

    @Test
    fun aPageLeftWithTheKeyboardUpIsRemembered() {
        left.leaving(true)
        left.landed(b)
        assertTrue(a in left)
        assertFalse(b in left)
    }

    @Test
    fun onlyTheLastTimeCounts() {
        left.leaving(true)
        left.landed(b)
        left.leaving(false)
        left.landed(a)
        left.leaving(false)
        left.landed(b)
        assertFalse(a in left)
    }

    @Test
    fun lookingAroundInTheOverviewLeavesNoPage() {
        left.leaving(true)
        left.leaving(false)
        left.landed(a)
        assertFalse(a in left)
        left.leaving(false)
        left.landed(b)
        assertFalse("nor does it count the next time", a in left)
    }

    @Test
    fun thePageTheOverviewWasOpenedFromIsLeftOnceAnotherIsPicked() {
        left.leaving(true)
        left.leaving(false)
        left.landed(b)
        assertTrue(a in left)
    }
}
