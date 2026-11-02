package dev.nickolaj.pocketnix.terminal

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

class TerminalThemeTest {
    @After
    fun reset() = TerminalTheme.apply(emptyMap())

    @Test
    fun dropsWhatTermuxWouldReject() {
        val p = TerminalTheme.properties(
            mapOf(
                "background" to "#1e1e2e",
                "color15" to "#a6adc8",
                "color255" to "#000000",
                "color256" to "#000000",
                "colour1" to "#ffffff",
                "foreground" to "white"
            )
        )
        assertEquals(setOf("background", "color15", "color255"), p.stringPropertyNames())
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
            "Foreground", "COLOR1", "foregroundbackground", "foreground\n", "color\u0663"
        )
        val p = TerminalTheme.properties((good + bad).associateWith { "#000000" })
        assertEquals(good, p.stringPropertyNames())
    }

    @Test
    fun appliesTheBackground() {
        TerminalTheme.apply(mapOf("background" to "#1e1e2e", "foreground" to "#cdd6f4"))
        assertEquals(0xff1e1e2e.toInt(), TerminalTheme.background)
        assertEquals(0xffcdd6f4.toInt(), TerminalTheme.foreground)
    }
}
