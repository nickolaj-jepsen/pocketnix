package dev.nickolaj.pocketnix.coreui

import dev.nickolaj.pocketnix.coreui.KeyTouch.Key
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyTouchTest {
    /** A finger down in the middle of a key of 40 by 30. */
    private fun touch(popup: Boolean = false) = KeyTouch(width = 40f, height = 30f, downY = 15f, popup = popup, swipe = 24f, slackX = 8f, slackY = 8f)

    @Test
    fun aTapSendsTheKey() {
        for (popup in listOf(false, true)) assertEquals(Key.ITSELF, touch(popup).lifted())
    }

    @Test
    fun aFingerThatRollsALittlePastTheEdgeStillTaps() {
        for ((x, y) in listOf(-7f to 15f, 47f to 15f, 20f to 37f, 20f to -7f)) {
            assertEquals("$x $y", Key.ITSELF, touch().apply { moved(x, y) }.lifted())
        }
    }

    @Test
    fun slidingOffCancelsAlsoWhenTheFingerComesBack() {
        for ((x, y) in listOf(-9f to 15f, 49f to 15f, 20f to 39f, 20f to -9f)) {
            val t = touch()
            t.moved(x, y)
            assertFalse("$x $y", t.holds)
            assertNull("$x $y", t.lifted())
            t.moved(20f, 15f)
            assertNull("back from $x $y", t.lifted())
        }
    }

    @Test
    fun aSwipeUpSendsThePopupKeyWhereverItEnds() {
        val t = touch(popup = true)
        t.moved(20f, -10f)
        assertFalse("no repeat on the way", t.holds)
        t.moved(60f, -40f)
        assertEquals(Key.POPUP, t.lifted())
        t.moved(20f, 15f)
        assertEquals(Key.POPUP, t.lifted())
    }

    @Test
    fun aSwipeUpCutShortSendsNothingAndTakenBackTheKey() {
        val t = touch(popup = true)
        t.moved(20f, -8.5f)
        assertNull(t.lifted())
        t.moved(20f, 10f)
        assertEquals(Key.ITSELF, t.lifted())
    }

    @Test
    fun aKeyWithAPopupIsCancelledSidewaysAndDownToo() {
        for ((x, y) in listOf(49f to 15f, 20f to 39f)) assertNull("$x $y", touch(popup = true).apply { moved(x, y) }.lifted())
    }

    @Test
    fun aRepeatedKeySendsNothingAtTheEnd() {
        assertNull(touch().apply { repeated() }.lifted())
    }

    @Test
    fun aRepeatedKeySendsNoPopupKeyAndSlidingOffEndsIt() {
        val t = touch(popup = true)
        t.repeated()
        assertTrue(t.holds)
        t.moved(20f, -40f)
        assertFalse(t.holds)
        assertNull(t.lifted())
    }
}
