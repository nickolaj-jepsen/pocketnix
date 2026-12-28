package dev.nickolaj.pocketnix.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PtyEndTest {
    private val worded: List<(Boolean) -> PtyEnd> = listOf(PtyEnd::Lost, { PtyEnd.Refused("why", it) }, { PtyEnd.Unreachable("why", it) }, { PtyEnd.Failed("why", it) })

    /** [TerminalController.enter] goes by the same. */
    @Test
    fun enterTriesAgainOnlyWhereTheSessionIsKept() {
        for (end in worded) {
            for (kept in listOf(true, false)) {
                val text = end(kept).text("desk")!!
                assertEquals(text, kept, text.endsWith("press Enter to try again"))
                assertEquals(text, !kept, text.endsWith("press Enter to close"))
            }
        }
        assertTrue(PtyEnd.Gone.text("desk").endsWith("press Enter to close"))
    }

    @Test
    fun theRowUnderAnEndedTerminalSaysHowItsProgramExited() {
        assertEquals(listOf("Exited", "Exited (code 1)", "Exited (signal 9)"), listOf(0, 1, -9).map { PtyEnd.Exited(it).brief })
    }

    /** It stays in the text above the session that goes on, at each loss. */
    @Test
    fun aLostLinksLineIsShort() {
        assertEquals("Connection to desk lost - press Enter to try again", PtyEnd.Lost(kept = true).text("desk"))
    }

    @Test
    fun aLostLinkAndAGoneSessionNameTheHost() {
        for (end in listOf(PtyEnd.Lost(true), PtyEnd.Lost(false), PtyEnd.Gone)) assertTrue("$end", "desk" in end.text("desk")!!)
    }
}
