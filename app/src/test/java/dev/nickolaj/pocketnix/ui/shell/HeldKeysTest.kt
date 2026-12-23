package dev.nickolaj.pocketnix.ui.shell

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Test

class HeldKeysTest {
    private val held = HeldKeys()
    private val ctrlAlt = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON or KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON

    @Test
    fun theStateNamesItsModifiers() {
        assertEquals(setOf(Modifier.CTRL, Modifier.ALT), modifiersOf(ctrlAlt))
        assertEquals(setOf(Modifier.SHIFT, Modifier.META), modifiersOf(KeyEvent.META_SHIFT_ON or KeyEvent.META_META_ON or KeyEvent.META_NUM_LOCK_ON))
        assertEquals(emptySet<Modifier>(), modifiersOf(KeyEvent.META_CAPS_LOCK_ON))
    }

    /** By its own scan code: caps lock made a Ctrl key is one to the guest under the number it went down by. */
    @Test
    fun whatWentDownGoesUpWithTheStateItLeaves() {
        held.passed(KeyEvent.KEYCODE_CTRL_LEFT, 58, down = true)
        held.passed(KeyEvent.KEYCODE_ALT_LEFT, 56, down = true)
        assertEquals(
            listOf(
                KeyUp(KeyEvent.KEYCODE_CTRL_LEFT, 58, KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON or KeyEvent.META_NUM_LOCK_ON),
                KeyUp(KeyEvent.KEYCODE_ALT_LEFT, 56, KeyEvent.META_NUM_LOCK_ON)
            ),
            held.release(setOf(Modifier.CTRL, Modifier.ALT), ctrlAlt or KeyEvent.META_NUM_LOCK_ON)
        )
    }

    @Test
    fun aKeyIsReleasedOnce() {
        held.passed(KeyEvent.KEYCODE_CTRL_LEFT, 29, down = true)
        held.release(setOf(Modifier.CTRL), ctrlAlt)
        assertEquals(emptyList<KeyUp>(), held.release(setOf(Modifier.CTRL), ctrlAlt))
    }

    @Test
    fun onlyTheShellsOwnModifiersStillDownAreReleased() {
        held.passed(KeyEvent.KEYCODE_C, 46, down = true)
        held.passed(KeyEvent.KEYCODE_SHIFT_LEFT, 42, down = true)
        held.passed(KeyEvent.KEYCODE_ALT_RIGHT, 100, down = true)
        held.passed(KeyEvent.KEYCODE_ALT_RIGHT, 100, down = false)
        assertEquals(emptyList<KeyUp>(), held.release(setOf(Modifier.CTRL, Modifier.ALT), 0))
    }
}
