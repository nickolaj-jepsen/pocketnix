package dev.nickolaj.pocketnix.coreui

import android.view.KeyEvent
import dev.nickolaj.pocketnix.coreui.Modifiers.Holder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeysTest {
    @Test
    fun namedKeysAreKeyCodes() {
        assertEquals(KeyAction.Code(KeyEvent.KEYCODE_ESCAPE), ExtraKeys.action("ESC"))
        assertEquals(KeyAction.Code(KeyEvent.KEYCODE_DPAD_UP), ExtraKeys.action("UP"))
        assertEquals(KeyAction.Code(KeyEvent.KEYCODE_PAGE_DOWN), ExtraKeys.action("PGDN"))
        assertEquals(KeyAction.Code(KeyEvent.KEYCODE_F12), ExtraKeys.action("F12"))
        // Termux's aliases and any case.
        assertEquals(KeyAction.Code(KeyEvent.KEYCODE_PAGE_UP), ExtraKeys.action("page_up"))
        assertEquals(KeyAction.Code(KeyEvent.KEYCODE_DEL), ExtraKeys.action("BACKSPACE"))
    }

    @Test
    fun modifierNamesToggle() {
        assertEquals(KeyAction.Toggle(Modifier.CTRL), ExtraKeys.action("CTRL"))
        assertEquals(KeyAction.Toggle(Modifier.CTRL), ExtraKeys.action("control"))
        assertEquals(KeyAction.Toggle(Modifier.FN), ExtraKeys.action("FN"))
    }

    @Test
    fun anythingElseIsTypedLiterally() {
        assertEquals(KeyAction.Text("-"), ExtraKeys.action("-"))
        assertEquals(KeyAction.Text("|"), ExtraKeys.action("|"))
        assertEquals(KeyAction.Text("ls -la"), ExtraKeys.action("ls -la"))
    }

    @Test
    fun arrowsIsThePadInAnyCase() {
        assertTrue(ExtraKeys.isArrows("arrows"))
        assertFalse(ExtraKeys.isArrows("UP"))
    }

    @Test
    fun labels() {
        assertEquals("↑", ExtraKeys.label("UP"))
        assertEquals("esc", ExtraKeys.label("escape"))
        assertEquals("ctrl", ExtraKeys.label("CTRL"))
        assertEquals("pgup", ExtraKeys.label("PGUP"))
        assertEquals("~", ExtraKeys.label("~"))
    }

    @Test
    fun spokenNamesAreWords() {
        assertEquals("Up", ExtraKeys.spoken("UP"))
        assertEquals("Escape", ExtraKeys.spoken("esc"))
        assertEquals("Page down", ExtraKeys.spoken("PAGE_DOWN"))
        assertEquals("Backspace", ExtraKeys.spoken("BKSP"))
        assertEquals("F5", ExtraKeys.spoken("F5"))
        assertEquals("Control", ExtraKeys.spoken("CTRL"))
        assertEquals("~", ExtraKeys.spoken("~"))
    }

    @Test
    fun fnCombinationsFollowTermux() {
        assertEquals(KeyAction.Code(KeyEvent.KEYCODE_DPAD_UP), FnKeys.action('w'.code))
        assertEquals(KeyAction.Code(KeyEvent.KEYCODE_DPAD_LEFT), FnKeys.action('A'.code))
        assertEquals(KeyAction.Code(KeyEvent.KEYCODE_F1), FnKeys.action('1'.code))
        assertEquals(KeyAction.Code(KeyEvent.KEYCODE_F9), FnKeys.action('9'.code))
        assertEquals(KeyAction.Code(KeyEvent.KEYCODE_F10), FnKeys.action('0'.code))
        assertEquals(KeyAction.Code(KeyEvent.KEYCODE_ESCAPE), FnKeys.action('e'.code))
        assertEquals(KeyAction.Text("|"), FnKeys.action('l'.code))
        assertEquals(KeyAction.Text("\u001bb"), FnKeys.action('b'.code))
        assertNull(FnKeys.action('z'.code))
    }

    @Test
    fun aTappedModifierAppliesToOneKey() {
        val m = Modifiers()
        m.tap(Modifier.CTRL)
        assertTrue(m.active(Modifier.CTRL))
        assertTrue(m.consume(Modifier.CTRL))
        assertFalse(m.consume(Modifier.CTRL))
    }

    @Test
    fun aDoubleTappedModifierLocksUntilTappedAgain() {
        val m = Modifiers()
        m.tap(Modifier.ALT)
        m.tap(Modifier.ALT)
        assertEquals(Modifiers.State.LOCKED, m.states.value[Modifier.ALT])
        assertTrue(m.consume(Modifier.ALT))
        assertTrue(m.consume(Modifier.ALT))
        m.tap(Modifier.ALT)
        assertFalse(m.consume(Modifier.ALT))
    }

    @Test
    fun aHeldVolumeKeyAppliesWhileDown() {
        val m = Modifiers()
        m.hold(Modifier.CTRL, Holder.VOLUME_KEY)
        assertEquals(Modifiers.State.HELD, m.states.value[Modifier.CTRL])
        assertTrue(m.consume(Modifier.CTRL))
        assertTrue(m.consume(Modifier.CTRL))
        m.letGo(Modifier.CTRL, Holder.VOLUME_KEY)
        assertEquals(Modifiers.State.OFF, m.states.value[Modifier.CTRL])
        assertFalse(m.consume(Modifier.CTRL))
    }

    @Test
    fun whatHoldsAModifierLetsGoOfItsOwn() {
        val m = Modifiers()
        m.hold(Modifier.CTRL, Holder.VOLUME_KEY)
        m.hold(Modifier.CTRL, Holder.TOUCH)
        m.letGo(Modifier.CTRL, Holder.TOUCH)
        assertTrue(m.active(Modifier.CTRL))
        m.letGo(Modifier.CTRL, Holder.VOLUME_KEY)
        assertFalse(m.active(Modifier.CTRL))
    }

    @Test
    fun aHoldWithoutAKeyIsATap() {
        val m = Modifiers()
        m.hold(Modifier.CTRL, Holder.TOUCH)
        assertTrue(m.letGo(Modifier.CTRL, Holder.TOUCH))
    }

    @Test
    fun aHoldThatAKeyWasTypedWithIsNone() {
        val m = Modifiers()
        m.hold(Modifier.CTRL, Holder.TOUCH)
        assertFalse(m.chorded(Modifier.CTRL, Holder.TOUCH))
        m.consume(Modifier.CTRL)
        assertTrue(m.chorded(Modifier.CTRL, Holder.TOUCH))
        assertFalse(m.letGo(Modifier.CTRL, Holder.TOUCH))
    }

    @Test
    fun aHoldThatWasTakenAwayIsNoTapEither() {
        val m = Modifiers()
        m.hold(Modifier.CTRL, Holder.TOUCH)
        m.releaseHeld()
        assertFalse(m.letGo(Modifier.CTRL, Holder.TOUCH))
    }

    @Test
    fun aTappedModifierIsUsedUpWhileItIsHeldToo() {
        val m = Modifiers()
        m.tap(Modifier.CTRL)
        m.hold(Modifier.CTRL, Holder.TOUCH)
        assertTrue(m.consume(Modifier.CTRL))
        m.letGo(Modifier.CTRL, Holder.TOUCH)
        assertFalse(m.active(Modifier.CTRL))
    }

    @Test
    fun aHeldKeyWhoseKeyUpWentElsewhereIsReleased() {
        val m = Modifiers()
        m.tap(Modifier.ALT)
        m.tap(Modifier.ALT)
        m.hold(Modifier.CTRL, Holder.VOLUME_KEY)
        m.releaseHeld()
        assertFalse(m.consume(Modifier.CTRL))
        // A locked tap is the user's own, not a lost key-up.
        assertTrue(m.consume(Modifier.ALT))
    }
}
