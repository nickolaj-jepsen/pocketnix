package dev.nickolaj.pocketnix.terminal

import kotlin.math.roundToInt

/** The terminals' text size: stored in pixels, as a pinch sets it, with 0 for the default, and shown in whole dp. */
object TextSize {
    internal const val MIN_PX = 12
    internal const val MAX_PX = 96
    private const val DEFAULT_DP = 12

    /** The size that [stored] is, on a screen of [density]. */
    fun px(stored: Int, density: Float): Int = if (stored > 0) stored else (DEFAULT_DP * density).toInt()

    // The default's pixels are rounded down, which on some screens is a whole dp less.
    fun dp(stored: Int, density: Float): Int = if (isDefault(stored, density)) DEFAULT_DP else (stored / density).roundToInt()

    fun isDefault(stored: Int, density: Float): Boolean = px(stored, density) == px(0, density)

    /** What to store for a size [by] dp from [stored]; null past what a pinch can reach. */
    fun stepped(stored: Int, by: Int, density: Float): Int? {
        val dp = dp(stored, density) + by
        if (dp == DEFAULT_DP) return 0
        return (dp * density).roundToInt().takeIf { it in MIN_PX..MAX_PX }
    }
}
