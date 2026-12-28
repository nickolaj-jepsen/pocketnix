package dev.nickolaj.pocketnix.ui.shell

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LeftTypingTest {
    private val a = Focus.On(ColumnId(1))
    private val b = Focus.On(ColumnId(2))
    private val left = LeftTyping<Focus>().apply { land(a) }

    private fun LeftTyping<Focus>.land(at: Focus, terminal: Boolean = false) = landed(at, terminal)

    /** Leaves the page in front for [to], with the keyboard [up] until then. */
    private fun go(to: Focus, up: Boolean, terminal: Boolean = false): Boolean {
        left.leaving(up)
        return left.land(to, terminal)
    }

    @Test
    fun aPageLeftWithTheKeyboardUpHasItAgain() {
        assertFalse(go(b, up = true))
        assertTrue(go(a, up = false))
        assertFalse("nobody typed there", go(b, up = false))
    }

    @Test
    fun onlyTheLastTimeCounts() {
        go(b, up = true)
        go(a, up = false)
        go(b, up = false)
        assertFalse(go(a, up = false))
    }

    @Test
    fun aPageLeftForATerminalWithoutTheKeyboardStaysSo() {
        go(b, up = true, terminal = true)
        assertFalse(go(a, up = false))
    }

    @Test
    fun aTerminalIsNoReasonOnceItIsLeft() {
        go(b, up = true, terminal = true)
        go(Focus.Launcher, up = false)
        assertTrue(go(a, up = false))
    }

    @Test
    fun aLandingOnTheSamePageBringsNothingBack() {
        go(b, up = true)
        assertTrue(go(a, up = false))
        assertFalse(go(a, up = false))
    }

    @Test
    fun lookingAroundInTheOverviewLeavesNoPage() {
        left.leaving(true)
        left.leaving(false)
        assertFalse(left.land(a))
        go(b, up = false)
        assertFalse("nor does it count the next time", go(a, up = false))
    }

    @Test
    fun thePageTheOverviewWasOpenedFromIsLeftOnceAnotherIsPicked() {
        left.leaving(true)
        left.leaving(false)
        left.land(b)
        assertTrue(go(a, up = false))
    }
}
