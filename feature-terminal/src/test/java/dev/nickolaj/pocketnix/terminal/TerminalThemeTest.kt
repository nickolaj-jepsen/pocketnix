package dev.nickolaj.pocketnix.terminal

import org.junit.Assert.assertEquals
import org.junit.Test

class TerminalThemeTest {
    private val base = TerminalPalette(IntArray(256) { 0xff000000.toInt() or it }, 0xff111111.toInt(), 0xff000000.toInt(), 0xff222222.toInt())

    @Test
    fun dropsWhatIsNoColor() {
        val p = acceptedColors(
            mapOf(
                "background" to "#1e1e2e",
                "color15" to "#a6adc8",
                "color255" to "#000000",
                "color256" to "#000000",
                "colour1" to "#ffffff",
                "foreground" to "white"
            )
        )
        assertEquals(setOf("background", "color15", "color255"), p.keys)
    }

    // The same keys as checks.wire-patterns, which judges them through the module.
    @Test
    fun judgesKeysWhole() {
        val good = setOf(
            "foreground", "background", "cursor", "color0", "color9", "color10", "color99",
            "color100", "color199", "color200", "color249", "color250", "color255"
        )
        val bad = setOf(
            "color256", "color300", "color1000", "color01", "color", "color-1", "cursor2",
            "Foreground", "COLOR1", "foregroundbackground", "foreground\n", "color٣"
        )
        assertEquals(good, acceptedColors((good + bad).associateWith { "#000000" }).keys)
    }

    @Test
    fun colorsGoOverThePalette() {
        val p = base.with(mapOf("background" to "#1e1e2e", "foreground" to "#cdd6f4", "cursor" to "#f5e0dc", "color3" to "#a6adc8"))
        assertEquals(0xff1e1e2e.toInt(), p.background)
        assertEquals(0xffcdd6f4.toInt(), p.foreground)
        assertEquals(0xfff5e0dc.toInt(), p.cursor)
        assertEquals(0xffa6adc8.toInt(), p.indexed[3])
        assertEquals("the others stay", 0xff000004.toInt(), p.indexed[4])
    }

    @Test
    fun aCursorWithoutAColorShowsOnTheBackground() {
        assertEquals(0xffffffff.toInt(), base.with(mapOf("background" to "#1e1e2e")).cursor)
        assertEquals(0xff000000.toInt(), base.with(mapOf("background" to "#eff1f5")).cursor)
        assertEquals("pure black keeps it", 0xff222222.toInt(), base.with(mapOf("background" to "#000000")).cursor)
    }
}
