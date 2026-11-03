package dev.nickolaj.pocketnix.terminal

import dev.nickolaj.pocketnix.agent.Wire
import kotlin.math.floor
import kotlin.math.sqrt

private val COLOR_KEY = Regex(Wire.COLOR_KEY)
private val COLOR_VALUE = Regex("#[0-9a-fA-F]{6}")
private val INDEXED_KEY = Regex("color([0-9]+)")

// Background brightness, of 255, from which the cursor goes from white to black.
private const val BRIGHT_BACKGROUND = 130

/** The entries of a module's colours that name a colour; the rest are dropped rather than failing the whole theme. */
internal fun acceptedColors(colors: Map<String, String>): Map<String, String> = colors.filter { (k, v) -> COLOR_KEY.matches(k) && COLOR_VALUE.matches(v) }

/** A terminal's default colours, as ARGB ints: [indexed] holds the 256 of the palette. */
class TerminalPalette(val indexed: IntArray, val foreground: Int, val background: Int, val cursor: Int) {
    /**
     * This palette with a module's [colors] over it ([acceptedColors]). Without
     * a colour of its own the cursor is whichever of white and black shows on
     * the background, and a pure black background leaves it as it was.
     */
    fun with(colors: Map<String, String>): TerminalPalette {
        val accepted = acceptedColors(colors).mapValues { (_, v) -> 0xff000000.toInt() or v.substring(1).toInt(16) }
        val palette = indexed.copyOf()
        for ((k, v) in accepted) INDEXED_KEY.matchEntire(k)?.let { palette[it.groupValues[1].toInt()] = v }
        val back = accepted["background"] ?: background
        return TerminalPalette(palette, accepted["foreground"] ?: foreground, back, accepted["cursor"] ?: cursorOn(back, cursor))
    }

    private fun cursorOn(back: Int, otherwise: Int): Int {
        val (r, g, b) = listOf(16, 8, 0).map { ((back shr it) and 0xff).toDouble() }
        val brightness = floor(sqrt(r * r * 0.241 + g * g * 0.691 + b * b * 0.068)).toInt()
        return when {
            brightness == 0 -> otherwise
            brightness < BRIGHT_BACKGROUND -> 0xffffffff.toInt()
            else -> 0xff000000.toInt()
        }
    }
}
