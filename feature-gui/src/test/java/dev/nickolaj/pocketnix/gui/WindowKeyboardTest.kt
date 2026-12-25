package dev.nickolaj.pocketnix.gui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WindowKeyboardTest {
    private var allowed = true
    private val phone = FakePhone()
    private val keyboard = WindowKeyboard(phone) { allowed }

    private class FakePhone : WindowKeyboard.Phone {
        override var up = false
        override var windowFocused = true
        val calls = ArrayList<String>()
        val posted = ArrayList<() -> Unit>()

        override fun focusView() {
            calls += "focus"
        }

        override fun show() {
            calls += "show"
            up = true
        }

        override fun hide() {
            calls += "hide"
            up = false
        }

        override fun post(delayMs: Long, block: () -> Unit) {
            posted += block
        }

        /** Whatever was posted is due. */
        fun settle() {
            val due = posted.toList()
            posted.clear()
            for (block in due) block()
        }
    }

    /** The strip's focus reaches the page, or leaves it. */
    private fun page(focused: Boolean) {
        allowed = focused
        keyboard.pageFocus(focused)
    }

    @Test
    fun aTextInputTakesTheFocusAndOpensTheKeyboard() {
        keyboard.sessionStarted()
        assertEquals(listOf("focus", "show"), phone.calls)
        keyboard.sessionEnded()
        phone.settle()
        assertFalse(phone.up)
    }

    /** A menu that leaves the keyboard open takes the window focus, or gives it back; the client's text input goes with it. */
    private fun menu(open: Boolean) {
        phone.windowFocused = !open
        keyboard.windowFocus(!open, inSession = open)
        if (open) keyboard.sessionEnded()
    }

    @Test
    fun aMenuOverTheTextInputLeavesItsKeyboard() {
        keyboard.sessionStarted()
        menu(open = true)
        phone.settle()
        assertTrue("under the menu", phone.up)
        menu(open = false)
        keyboard.sessionStarted()
        phone.settle()
        assertTrue("and after it", phone.up)
    }

    @Test
    fun theKeyboardGoesAfterAMenuThatTheTextInputDoesNotOutlive() {
        keyboard.sessionStarted()
        menu(open = true)
        menu(open = false)
        phone.settle()
        assertFalse(phone.up)
    }

    @Test
    fun aKeyboardPutAwayFromAMenuStaysAway() {
        keyboard.sessionStarted()
        menu(open = true)
        keyboard.dismissed()
        phone.hide()
        menu(open = false)
        keyboard.sessionStarted()
        phone.settle()
        assertFalse(phone.up)
        keyboard.touched()
        keyboard.sessionStarted()
        assertTrue("until a text field is touched", phone.up)
    }

    @Test
    fun aKeyboardPutAwayOverItsWindowComesWithTheNextTextInput() {
        keyboard.toggle()
        keyboard.dismissed()
        phone.hide()
        keyboard.sessionStarted()
        assertTrue(phone.up)
        keyboard.sessionEnded()
        phone.settle()
        assertFalse("and goes with it", phone.up)
    }

    @Test
    fun aKeyboardOpenedByItsButtonOutlivesTheTextInput() {
        keyboard.toggle()
        keyboard.sessionStarted()
        keyboard.sessionEnded()
        phone.settle()
        assertTrue(phone.up)
    }

    @Test
    fun anUnfocusedPageNeitherTakesTheFocusNorOpensTheKeyboard() {
        page(focused = false)
        keyboard.sessionStarted()
        keyboard.toggle()
        assertEquals(emptyList<String>(), phone.calls)
    }

    @Test
    fun anUnfocusedPageNeverHidesTheKeyboard() {
        keyboard.sessionStarted()
        page(focused = false)
        // Another page's by now.
        phone.up = true
        phone.calls.clear()
        keyboard.sessionEnded()
        keyboard.toggle()
        phone.settle()
        assertEquals(emptyList<String>(), phone.calls)
    }

    @Test
    fun movingToAnotherFieldKeepsTheKeyboardUp() {
        keyboard.sessionStarted()
        keyboard.sessionEnded()
        keyboard.sessionStarted()
        phone.settle()
        assertFalse("hide" in phone.calls)
    }

    @Test
    fun theButtonOverridesAHideThatWaits() {
        keyboard.sessionStarted()
        keyboard.sessionEnded()
        phone.up = false
        keyboard.toggle()
        phone.settle()
        assertTrue(phone.up)
    }

    @Test
    fun aHideThatWaitsIsNotTheNextPages() {
        keyboard.sessionStarted()
        keyboard.sessionEnded()
        page(focused = false)
        page(focused = true)
        phone.settle()
        assertFalse("hide" in phone.calls)
    }

    @Test
    fun aWindowThatGoesHidesTheKeyboardAtOnce() {
        keyboard.sessionStarted()
        keyboard.sessionEnded()
        keyboard.release()
        assertFalse(phone.up)
    }

    @Test
    fun aWindowThatGoesUnderAMenuHidesTheKeyboardAtOnce() {
        keyboard.sessionStarted()
        menu(open = true)
        keyboard.release()
        assertFalse(phone.up)
    }

    @Test
    fun aPageThatLostTheFocusForgetsItsButton() {
        keyboard.toggle()
        page(focused = false)
        page(focused = true)
        keyboard.touched()
        keyboard.sessionStarted()
        keyboard.sessionEnded()
        phone.settle()
        assertFalse(phone.up)
    }

    @Test
    fun landingOnAPageWithATextInputLeavesTheKeyboardClosed() {
        page(focused = false)
        page(focused = true)
        keyboard.sessionStarted()
        assertEquals(listOf("focus"), phone.calls)
        // The user then taps a field.
        keyboard.touched()
        keyboard.sessionStarted()
        assertTrue(phone.up)
    }

    @Test
    fun aTextInputAfterWindowFocusCameBackKeepsTheKeyboardAsItWas() {
        phone.up = false
        keyboard.windowFocus(focused = false, inSession = true)
        keyboard.windowFocus(focused = true, inSession = false)
        keyboard.sessionStarted()
        assertFalse(phone.up)
    }

    @Test
    fun theButtonInAMenuWaitsForWindowFocus() {
        phone.windowFocused = false
        keyboard.toggle()
        assertEquals(emptyList<String>(), phone.calls)
        phone.windowFocused = true
        keyboard.windowFocus(focused = true, inSession = false)
        phone.posted.single()()
        assertEquals(listOf("focus", "show"), phone.calls)
    }
}
