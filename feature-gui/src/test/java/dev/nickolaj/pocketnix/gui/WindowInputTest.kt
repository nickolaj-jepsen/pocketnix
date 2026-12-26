package dev.nickolaj.pocketnix.gui

import android.view.KeyEvent
import android.view.MotionEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class WindowInputTest {
    private val window = 7
    private val other = 8
    private val guest = GuestModifiers()
    private val types = ArrayList<Int>()
    private val input = WindowInput(window, { types += it[0].toInt() }, { 1f }, Zoom(), guest)

    /** The stubs' MotionEvent answers 0 to everything: a press with nothing held. */
    private val press = MotionEvent::class.java.getDeclaredConstructor().apply { isAccessible = true }.newInstance()

    private fun click() = input.motion(press)

    @Test
    fun aClickFirstLetsGoOfAModifierReleasedElsewhere() {
        guest.tell(window, GuiWire.MOD_CTRL)
        click()
        assertEquals(listOf(GuiWire.MODIFIERS, GuiWire.POINTER_BUTTON), types)
    }

    @Test
    fun aTouchFirstLetsGoOfAModifierReleasedElsewhere() {
        guest.tell(window, GuiWire.MOD_CTRL)
        input.finger(press) { types += GuiWire.TOUCH_DOWN }
        assertEquals(listOf(GuiWire.MODIFIERS, GuiWire.TOUCH_DOWN), types)
    }

    @Test
    fun aPlainClickLeavesTheKeyboardWhereItIs() {
        guest.focused(other)
        click()
        assertEquals(listOf(GuiWire.POINTER_BUTTON), types)
    }

    @Test
    fun aPlainClickLeavesTheKeyboardWhereAModifierWasCancelled() {
        guest.tell(other, GuiWire.MOD_CTRL)
        guest.unsure()
        click()
        assertEquals(listOf(GuiWire.POINTER_BUTTON), types)
    }

    @Test
    fun aPlainClickLeavesTheKeyboardWhereAModifierIsHeld() {
        guest.tell(other, GuiWire.MOD_CTRL)
        click()
        assertEquals(listOf(GuiWire.POINTER_BUTTON), types)
    }

    @Test
    fun aPlainClickLeavesTheKeyboardWhereItIsWhenALockDiffers() {
        guest.tell(other, GuiWire.MOD_CAPS)
        click()
        assertEquals(listOf(GuiWire.POINTER_BUTTON), types)
    }

    @Test
    fun aClickSaysNothingIsHeldWhereAModifierWasCancelled() {
        guest.tell(window, GuiWire.MOD_CTRL)
        guest.unsure()
        click()
        assertEquals(listOf(GuiWire.MODIFIERS, GuiWire.POINTER_BUTTON), types)
    }

    @Test
    fun aModifierGoesWithAPressButNotWithAHoverOrACancel() {
        input.modifiers(MotionEvent.ACTION_HOVER_MOVE, CTRL)
        input.modifiers(MotionEvent.ACTION_CANCEL, CTRL)
        assertEquals(emptyList<Int>(), types)
        input.modifiers(MotionEvent.ACTION_DOWN, CTRL)
        assertEquals(listOf(GuiWire.MODIFIERS), types)
    }

    /** AltGr went up in the guest as the touch moved Android's focus. */
    @Test
    fun aTouchUnderAnAltGrTheGuestHasNoKeyForIsNoAltClick() {
        input.modifiers(MotionEvent.ACTION_DOWN, KeyEvent.META_ALT_ON or KeyEvent.META_ALT_RIGHT_ON)
        assertEquals(emptyList<Int>(), types)
        input.modifiers(MotionEvent.ACTION_DOWN, KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON)
        assertEquals(listOf(GuiWire.MODIFIERS), types)
    }

    @Test
    fun aModifierHeldInAnotherWindowIsNewToThisOne() {
        for (tell in listOf(guest::tellChanged, guest::tellHeld)) {
            guest.tell(other, GuiWire.MOD_CTRL)
            assertNotNull(tell(window, GuiWire.MOD_CTRL))
            assertNull(tell(window, GuiWire.MOD_CTRL))
        }
    }

    private companion object {
        const val CTRL = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
    }
}
