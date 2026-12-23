package dev.nickolaj.pocketnix.ui.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyboardRoomTest {
    private val k = KeyboardRoom()
    private val motion = Any()

    private fun open() {
        k.insets(900)
    }

    @Test
    fun thePageIsLeftAsItIsUntilTheKeyboardRests() {
        k.begins(motion)
        k.insets(900)
        assertTrue(k.moves(300))
        assertEquals(300, k.now)
        assertNull(k.taken)
        assertTrue(k.ends(motion))
        assertEquals(900, k.now)
        assertEquals(900, k.taken)
    }

    @Test
    fun withoutAnAnimationItIsThereAtOnce() {
        open()
        assertEquals(900, k.now)
        assertEquals(900, k.taken)
    }

    /** Or the page landed on would be laid out for the keyboard, and again without it. */
    @Test
    fun aKeyboardBeingHiddenTakesNothingFromThePage() {
        open()
        k.begins(motion)
        k.hidden()
        assertEquals(0, k.taken)
        k.insets(0)
        k.moves(400)
        assertEquals(0, k.taken)
        assertTrue("it's still seen", k.typing)
        k.ends(motion)
        assertEquals(0, k.taken)
        assertFalse(k.typing)
    }

    @Test
    fun oneThatComesBackWhileItIsHiddenTakesItsRoomAgain() {
        open()
        k.begins(motion)
        k.hidden()
        k.insets(0)
        val back = Any()
        k.begins(back)
        k.insets(900)
        k.ends(back)
        assertEquals(900, k.taken)
    }

    @Test
    fun oneThatAndroidDidNotHideTakesItsRoomAgain() {
        open()
        k.hidden()
        k.insets(900)
        assertEquals(900, k.taken)
    }

    @Test
    fun anAnimationWhoseEndIsNeverToldDoesNotHoldUpTheNext() {
        k.begins(motion)
        val next = Any()
        k.begins(next)
        k.insets(900)
        assertFalse(k.ends(motion))
        assertNull(k.taken)
        assertTrue(k.ends(next))
        assertEquals(900, k.taken)
    }

    @Test
    fun itsOpenHeightOutlastsIt() {
        open()
        k.insets(0)
        assertEquals(900, k.open)
        assertEquals(0, k.target)
    }

    @Test
    fun framesAfterTheRestAreLate() {
        k.begins(motion)
        k.insets(900)
        k.rest()
        assertFalse(k.moves(300))
        assertEquals(900, k.now)
    }
}
