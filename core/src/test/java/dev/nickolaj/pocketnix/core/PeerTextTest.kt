package dev.nickolaj.pocketnix.core

import org.junit.Assert.assertEquals
import org.junit.Test

class PeerTextTest {
    @Test
    fun plainTextIsLeftAlone() {
        assertEquals("desk.lan: køkken", peerText("desk.lan: køkken"))
    }

    @Test
    fun controlAndBidiCharactersGo() {
        assertEquals("a]0;pwnbcd", peerText("a\u001B]0;pwn\u0007b\u202Ec\r\nd\u2066"))
    }

    @Test
    fun lineSeparatorsAndTagCharactersGo() {
        assertEquals("ab", peerText("a\u2028b\u2029"))
        // A language tag, invisible, outside the 16-bit range.
        assertEquals("ab", peerText("a\uDB40\uDC41b"))
    }

    @Test
    fun aCharacterBeyondSixteenBitsStaysWholeAndTheCutWontSplitIt() {
        assertEquals("a\uD83D\uDE00", peerText("a\uD83D\uDE00"))
        assertEquals("a…", peerText("a\uD83D\uDE00b", max = 2))
    }

    @Test
    fun aLoneSurrogateGoes() {
        assertEquals("ab", peerText("a\uD83Db"))
    }

    @Test
    fun aLongTextIsCutOff() {
        assertEquals("abc…", peerText("abcdef", max = 3))
    }

    @Test
    fun linesStayWhereAsked() {
        assertEquals("a\nb", peerText("a\n\u001Bb", keepLines = true))
    }
}
