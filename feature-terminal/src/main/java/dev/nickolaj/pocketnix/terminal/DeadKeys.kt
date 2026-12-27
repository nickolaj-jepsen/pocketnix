package dev.nickolaj.pocketnix.terminal

import android.view.KeyCharacterMap

/** The accent a dead key types, which waits for the letter it goes on, as in Android's own text fields. */
internal class DeadKeys(
    /** [KeyCharacterMap.getDeadChar]. */
    private val combine: (accent: Int, codePoint: Int) -> Int,
    private val type: (String) -> Unit
) {
    private var waiting = 0

    /**
     * A key that types [char] (`KeyEvent.getUnicodeChar`'s answer, 0 for none) is down; a [shortcut] takes no accent. True
     * if the accent was all it was for. If not, the key is still to be typed, after the accent that didn't fit it.
     */
    fun press(char: Int, backspace: Boolean, shortcut: Boolean, repeated: Boolean): Boolean {
        val dead = char and KeyCharacterMap.COMBINING_ACCENT != 0
        if (dead && repeated) return true
        val codePoint = if (dead) char and KeyCharacterMap.COMBINING_ACCENT_MASK else char
        if (waiting != 0) {
            // Nothing showed the accent, so it is what a backspace deletes.
            val together = if (backspace || shortcut || codePoint == 0) 0 else combine(waiting, codePoint)
            if (backspace || together > 0) {
                waiting = 0
                if (together > 0) send(together)
                return true
            }
            settle()
        }
        if (dead) waiting = codePoint
        return dead
    }

    /** Types the accent that waits, which what comes now can't go under. */
    fun settle() {
        val accent = waiting
        if (accent == 0) return
        waiting = 0
        send(accent)
    }

    private fun send(codePoint: Int) = type(String(Character.toChars(plainAccent(codePoint))))
}

/** [codePoint], or for an accent a hardware keyboard types by itself the ASCII character terminal programs expect. */
internal fun plainAccent(codePoint: Int): Int = when (codePoint) {
    0x02DC -> '~'.code
    0x02CB -> '`'.code
    0x02C6 -> '^'.code
    else -> codePoint
}
