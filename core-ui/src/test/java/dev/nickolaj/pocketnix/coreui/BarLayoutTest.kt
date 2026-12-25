package dev.nickolaj.pocketnix.coreui

import dev.nickolaj.pocketnix.agent.ExtraKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BarLayoutTest {
    private fun key(name: String, popup: String? = null) = ExtraKey(name, popup, null)

    private fun BarLayout.names() = faces.map { face -> face.map { it.key } }

    private val five = listOf("ESC", "CTRL", "TAB", "ARROWS", "ENTER")

    @Test
    fun anUprightPhoneHasTheTitleAndFiveKeysAndTheRestInTurn() {
        for (width in listOf(411f, 448f)) {
            val bar = barLayout(width, defaultExtraKeys)
            assertTrue("$width", bar.titled)
            assertEquals(44f, bar.key)
            assertEquals(listOf(five, listOf("ALT", "HOME", "END", "PGUP", "PGDN"), listOf("DEL", "/", "-", "~", "_")), bar.names())
        }
    }

    @Test
    fun aNarrowBarGivesTheTitlesRoomToTheKeys() {
        val bar = barLayout(360f, defaultExtraKeys)
        assertFalse(bar.titled)
        assertEquals(40.8f, bar.key, 0.01f)
        assertEquals(five, bar.names().first())
        assertEquals("on the narrowest", 32.8f, barLayout(320f, defaultExtraKeys).key, 0.01f)
    }

    @Test
    fun aWideBarHasEveryKeyAtOnce() {
        val bar = barLayout(900f, defaultExtraKeys)
        assertTrue(bar.titled)
        assertEquals(listOf(listOf("ESC", "CTRL", "TAB", "ARROWS", "ALT", "HOME", "END", "PGUP", "PGDN", "DEL", "/", "-", "~", "_", "ENTER")), bar.names())
    }

    @Test
    fun wideButNotWideEnoughItHasWhatFitsAndTurnsToTheRest() {
        val bar = barLayout(620f, defaultExtraKeys)
        assertEquals(9, bar.faces.first().size)
        assertEquals("ENTER", bar.faces.first().last().key)
        assertEquals("each key once", 15, bar.names().flatten().distinct().size)
        assertEquals(15, bar.names().flatten().size)
    }

    @Test
    fun whateverTheWidthItsPartsFit() {
        for (width in 320..1200) {
            val bar = barLayout(width.toFloat(), defaultExtraKeys)
            val turns = if (bar.faces.size > 1) 44f else 0f
            val others = if (bar.titled) 18f + 64f else 4f + 48f
            assertTrue("$width", others + 8 + bar.keys + 4 + turns + 44 + 4 <= width + 0.01f)
        }
    }

    @Test
    fun aConfiguredKeyThatTheBarHasIsNotThereTwiceAndItsPopupIsAKeyOfItsOwn() {
        val bar = barLayout(448f, listOf(listOf(key("escape", popup = "~"), key("F5"), key("RETURN"), key("f5"))))
        assertEquals(listOf(five, listOf("F5", "~")), bar.names())
    }

    @Test
    fun aModifiersPopupIsAKeyOfItsOwnAsAHeldModifierIsAChord() {
        val bar = barLayout(448f, listOf(listOf(key("ALT", popup = "F1"), key("/", popup = "\\"))))
        assertEquals(listOf(key("ALT"), key("F1"), key("/", popup = "\\")), bar.faces.last())
    }

    @Test
    fun aPopupThatTheBarHasIsNotThereTwiceEither() {
        val bar = barLayout(448f, listOf(listOf(key("ALT", popup = "ESC"), key("CTRL", popup = "tab"), key("/", popup = "ESC"))))
        assertEquals(listOf(key("ALT"), key("/", popup = "ESC")), bar.faces.last())
        assertEquals(2, bar.faces.size)
    }

    @Test
    fun withNothingMoreConfiguredThereIsNothingToTurnTo() {
        assertEquals(listOf(five), barLayout(448f, listOf(listOf(key("ESC")))).names())
    }
}
