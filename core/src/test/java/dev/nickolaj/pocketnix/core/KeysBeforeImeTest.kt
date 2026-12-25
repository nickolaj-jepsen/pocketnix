package dev.nickolaj.pocketnix.core

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeysBeforeImeTest {
    private val keys = KeysBeforeIme()

    private fun down(code: Int, meta: Int = 0, repeat: Boolean = false, may: Boolean = true, types: Boolean = false) = keys.takes(code, true, repeat, meta, may) { types }

    private fun up(code: Int, meta: Int = 0, may: Boolean = true) = keys.takes(code, false, false, meta, may) { false }

    @Test
    fun aCombinationSkipsTheInputMethodWhole() {
        assertTrue(down(KeyEvent.KEYCODE_CTRL_LEFT, CTRL))
        assertTrue(down(KeyEvent.KEYCODE_C, CTRL))
        assertTrue(down(KeyEvent.KEYCODE_C, CTRL, repeat = true))
        assertTrue("after its modifier", up(KeyEvent.KEYCODE_CTRL_LEFT))
        assertTrue("and still held", down(KeyEvent.KEYCODE_C, repeat = true))
        assertTrue(up(KeyEvent.KEYCODE_C))
    }

    @Test
    fun ctrlAltAndMetaMakeACombinationAndShiftDoesnt() {
        for (meta in listOf(CTRL, ALT, META, CTRL or ALT, CTRL or SHIFT, CTRL or ALT_GR)) assertTrue("$meta", down(KeyEvent.KEYCODE_C, meta))
        for (meta in listOf(0, SHIFT, KeyEvent.META_CAPS_LOCK_ON, KeyEvent.META_NUM_LOCK_ON, KeyEvent.META_FUNCTION_ON)) assertFalse("$meta", down(KeyEvent.KEYCODE_C, meta))
    }

    @Test
    fun plainKeysAreTheInputMethods() {
        for (code in listOf(KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_SHIFT_LEFT)) {
            assertFalse(down(code))
            assertFalse(down(code, repeat = true))
            assertFalse(up(code))
        }
    }

    /** With Alt instead it's a combination, whatever the layout has under it. */
    @Test
    fun aCharacterUnderAltGrIsNoCombination() {
        assertTrue(down(KeyEvent.KEYCODE_ALT_RIGHT, ALT_GR))
        assertFalse(down(KeyEvent.KEYCODE_Q, ALT_GR, types = true))
        assertFalse(up(KeyEvent.KEYCODE_Q, ALT_GR))
        assertTrue("the layout has nothing there", down(KeyEvent.KEYCODE_F, ALT_GR))
        assertTrue(down(KeyEvent.KEYCODE_C, ALT, types = true))
    }

    /** Its release would be one of a key that the input method still holds the press of. */
    @Test
    fun aKeyPressedBeforeTheModifierStaysTheInputMethods() {
        assertFalse(down(KeyEvent.KEYCODE_A))
        assertTrue(down(KeyEvent.KEYCODE_CTRL_LEFT, CTRL))
        assertFalse(down(KeyEvent.KEYCODE_A, CTRL, repeat = true))
        assertFalse(up(KeyEvent.KEYCODE_A, CTRL))
    }

    @Test
    fun whereNoneMayBeTakenThoseUnderWayStillEnd() {
        assertTrue(down(KeyEvent.KEYCODE_CTRL_LEFT, CTRL))
        assertFalse(down(KeyEvent.KEYCODE_C, CTRL, may = false))
        assertFalse(up(KeyEvent.KEYCODE_C, CTRL, may = false))
        assertTrue(up(KeyEvent.KEYCODE_CTRL_LEFT, may = false))
    }

    @Test
    fun aKeyWhoseReleaseWasLostIsAnyKeyAgain() {
        assertTrue(down(KeyEvent.KEYCODE_C, CTRL))
        assertEquals(listOf(false, false), listOf(down(KeyEvent.KEYCODE_C), up(KeyEvent.KEYCODE_C)))
    }

    private companion object {
        const val CTRL = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        const val ALT = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
        const val ALT_GR = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_RIGHT_ON
        const val META = KeyEvent.META_META_ON or KeyEvent.META_META_LEFT_ON
        const val SHIFT = KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
    }
}
