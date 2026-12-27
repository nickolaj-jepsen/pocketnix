package dev.nickolaj.pocketnix.terminal

import android.view.KeyCharacterMap
import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Test

/** What reaches the terminal of a phone keyboard's edits, and in which order. */
class KeyboardTextTest {
    private val log = mutableListOf<String>()

    private inner class Terminal : TypedInto {
        override var attached = true

        override fun type(text: String) {
            log += "type:$text"
        }

        override fun key(keyCode: Int) {
            log += if (keyCode == KeyEvent.KEYCODE_DEL) "backspace" else "key:$keyCode"
        }

        override fun paste(text: String) {
            log += "paste:$text"
        }

        override fun write(text: String) {
            log += "write:$text"
        }
    }

    private inner class Held : KeyboardText.Held {
        var text = ""

        override fun take() = text.also { text = "" }

        override fun tellTaken(length: Int) {
            log += "taken:$length"
        }
    }

    private val terminal = Terminal()
    private val held = Held()
    private val deadKeys = DeadKeys({ _, _ -> 0 }, terminal::write)
    private val keyboard = KeyboardText(terminal, held, deadKeys)

    private fun commit(text: String) {
        held.text = text
        keyboard.commit()
    }

    @Test
    fun aReplacedWordIsDeletedBeforeTheNewOneIsTyped() {
        keyboard.delete(2)
        commit("the ")
        assertEquals(listOf("backspace", "backspace", "type:the "), log)
    }

    @Test
    fun aDeleteLeavesWhatIsBeingComposed() {
        held.text = "wor"
        keyboard.delete(1)
        assertEquals(listOf("backspace"), log)
        assertEquals("wor", held.text)
    }

    @Test
    fun whatIsBeingComposedIsTypedOnceAndTheKeyboardToldFirst() {
        held.text = "list files"
        keyboard.settle()
        keyboard.settle()
        // As the keyboard answers that it was told.
        keyboard.commit()
        assertEquals(listOf("taken:10", "type:list files"), log)
    }

    @Test
    fun theKeyboardHearsNothingWhileItComposesNothing() {
        keyboard.settle()
        assertEquals(emptyList<String>(), log)
    }

    @Test
    fun severalLinesAtOnceAreAPaste() {
        commit("make\r\nmake install\n")
        assertEquals(listOf("paste:make\r\nmake install\n"), log)
    }

    @Test
    fun enterAndALineThatEndsInItAreTyped() {
        for (text in listOf("\n", "\n\n", "ls\n", "ls")) commit(text)
        assertEquals(listOf("type:\n", "type:\n\n", "type:ls\n", "type:ls"), log)
    }

    @Test
    fun aLineEndOfTwoCharactersIsOneEnter() {
        commit("ls\r\n")
        assertEquals(listOf("type:ls\n"), log)
    }

    @Test
    fun aWaitingAccentGoesAheadOfTheText() {
        deadKeys.press(0x00B4 or KeyCharacterMap.COMBINING_ACCENT, backspace = false, shortcut = false, repeated = false)
        commit("ls")
        assertEquals(listOf("write:´", "type:ls"), log)
    }

    @Test
    fun textForNoTerminalIsDroppedNotKeptForTheNext() {
        terminal.attached = false
        commit("lost")
        terminal.attached = true
        commit("ls")
        assertEquals(listOf("type:ls"), log)
    }
}
