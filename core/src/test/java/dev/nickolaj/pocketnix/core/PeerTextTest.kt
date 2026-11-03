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
    fun aLongTextIsCutOff() {
        assertEquals("abc…", peerText("abcdef", max = 3))
    }

    @Test
    fun linesStayWhereAsked() {
        assertEquals("a\nb", peerText("a\n\u001Bb", keepLines = true))
    }
}
