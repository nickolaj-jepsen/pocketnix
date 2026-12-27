package dev.nickolaj.pocketnix.terminal

import android.view.KeyCharacterMap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeadKeysTest {
    private val typed = StringBuilder()

    // As KeyCharacterMap.getDeadChar: an accent on a space or on itself is the accent.
    private val keys = DeadKeys(
        { accent, codePoint ->
            when {
                codePoint == accent || codePoint == ' '.code -> accent
                accent == CIRCUMFLEX && codePoint == 'e'.code -> 'ê'.code
                else -> 0
            }
        },
        typed::append
    )

    private fun press(char: Int, shortcut: Boolean = false) = keys.press(char, backspace = false, shortcut, repeated = false)

    /** Presses a key as a view does, which types what the accent left of it. */
    private fun press(key: Char) {
        if (!press(key.code)) typed.append(key)
    }

    private fun dead(accent: Int, repeated: Boolean = false) = assertTrue(keys.press(accent or KeyCharacterMap.COMBINING_ACCENT, backspace = false, shortcut = false, repeated))

    @Test
    fun anAccentGoesOnItsLetter() {
        dead(CIRCUMFLEX)
        assertEquals("", typed.toString())
        press('e')
        press('e')
        assertEquals("êe", typed.toString())
    }

    @Test
    fun anAccentThatDoesNotFitIsTypedFirst() {
        dead(CIRCUMFLEX)
        press('x')
        dead(CIRCUMFLEX)
        press('\n')
        assertEquals("^x^\n", typed.toString())
    }

    @Test
    fun aKeyThatTypesNothingItselfFollowsTheAccent() {
        dead(CIRCUMFLEX)
        assertFalse(press(0))
        assertEquals("^", typed.toString())
    }

    @Test
    fun spaceAndTheSameAccentAgainTypeItOnce() {
        dead(TILDE)
        press(' ')
        dead(TILDE)
        dead(TILDE)
        press('e')
        assertEquals("~~e", typed.toString())
    }

    @Test
    fun anotherAccentTakesItsPlace() {
        dead(TILDE)
        dead(CIRCUMFLEX)
        press('e')
        assertEquals("~ê", typed.toString())
    }

    @Test
    fun aHeldDeadKeyIsOneAccent() {
        dead(CIRCUMFLEX)
        dead(CIRCUMFLEX, repeated = true)
        dead(CIRCUMFLEX, repeated = true)
        press('e')
        assertEquals("ê", typed.toString())
    }

    @Test
    fun backspaceTakesTheAccentBackAndNothingElse() {
        dead(CIRCUMFLEX)
        assertTrue(keys.press(0, backspace = true, shortcut = false, repeated = false))
        assertFalse(keys.press(0, backspace = true, shortcut = false, repeated = false))
        press('e')
        assertEquals("e", typed.toString())
    }

    @Test
    fun aShortcutsLetterTakesNoAccent() {
        dead(CIRCUMFLEX)
        assertFalse(press('e'.code, shortcut = true))
        assertEquals("^", typed.toString())
    }

    @Test
    fun aSettledAccentIsTypedOnce() {
        dead(GRAVE)
        keys.settle()
        keys.settle()
        press('e')
        assertEquals("`e", typed.toString())
    }

    private companion object {
        // Android's own characters for these accents.
        const val CIRCUMFLEX = 0x02C6
        const val TILDE = 0x02DC
        const val GRAVE = 0x02CB
    }
}
