package dev.nickolaj.pocketnix.terminal

import com.termux.terminal.TerminalColors
import com.termux.terminal.TextStyle
import dev.nickolaj.pocketnix.agent.Wire
import java.util.Properties

/** The module's terminal colors, applied to Termux's process-wide default palette. */
internal object TerminalTheme {
    private val key = Regex(Wire.COLOR_KEY)
    private val value = Regex("#[0-9a-fA-F]{6}")

    /** The entries Termux's scheme accepts; others are dropped rather than failing the whole theme. */
    fun properties(colors: Map<String, String>): Properties = Properties().apply {
        for ((k, v) in colors) if (key.matches(k) && value.matches(v)) setProperty(k, v)
    }

    /**
     * Makes [colors] the default palette for new emulators. Existing ones
     * pick it up through their own `mColors.reset()`.
     */
    fun apply(colors: Map<String, String>) {
        TerminalColors.COLOR_SCHEME.updateWith(properties(colors))
    }

    /** The current default background, as an ARGB int. */
    val background: Int get() = TerminalColors.COLOR_SCHEME.mDefaultColors[TextStyle.COLOR_INDEX_BACKGROUND]
    val foreground: Int get() = TerminalColors.COLOR_SCHEME.mDefaultColors[TextStyle.COLOR_INDEX_FOREGROUND]
}
