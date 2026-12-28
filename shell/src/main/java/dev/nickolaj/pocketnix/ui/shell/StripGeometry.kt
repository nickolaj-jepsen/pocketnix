package dev.nickolaj.pocketnix.ui.shell

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Where the strip's pages stand, in pixels. A page is an index in [Strip.stops], laid out over the whole strip and only
 * moved and scaled about its middle. A position counts pages: 1.5 is half way between the second and the third.
 */
data class StripGeometry(
    val width: Float,
    val height: Float,
    /** Between two pages at full size. */
    val gap: Float,
    val count: Int,
    /** What stands over the pages in the overview. */
    val overviewTop: Float = 0f
) {
    /** From one page to the next at full size. */
    val pitch: Float get() = width + gap

    fun translationX(page: Int, position: Float, zoom: Float): Float = (page - position) * pitch * zoom

    /**
     * How much further [page] stands from page [wide], which has the whole screen and so reaches [left] and [right] pixels
     * past its place: beside it, and in its own place once the strip is there or in the overview.
     */
    fun aside(page: Int, wide: Int, left: Float, right: Float, position: Float, zoom: Float): Float {
        val part = (1 - abs(position - wide)).coerceAtLeast(0f) * (1 - shrunk(zoom))
        return when {
            page > wide -> right * part
            page < wide -> -left * part
            else -> 0f
        }
    }

    /** Takes the pages' top edge to [overviewTop] as [zoom] goes to [OVERVIEW_ZOOM]. */
    fun translationY(zoom: Float): Float = top(zoom) - height * (1 - zoom) / 2

    /** The pages' lower edge, below the top of their place. */
    fun bottom(zoom: Float): Float = top(zoom) + height * zoom

    /** How far that edge goes between the shell and the overview. */
    val way: Float get() = bottom(1f) - bottom(OVERVIEW_ZOOM)

    private fun top(zoom: Float) = overviewTop * (1 - zoom) / (1 - OVERVIEW_ZOOM)

    /** How far the strip is on its way to the overview: 0 in the shell, 1 there. */
    fun shrunk(zoom: Float): Float = ((1 - zoom) / (1 - OVERVIEW_ZOOM)).coerceIn(0f, 1f)

    fun onScreen(page: Int, position: Float, zoom: Float): Boolean = page in 0 until count && abs(translationX(page, position, zoom)) < width * (1 + zoom) / 2

    /** The page at a point, with what stands over it; null below the pages, past the ends and where one that went leaves room. For [shift] see [StripMotion.shift]. */
    fun pageAt(x: Float, y: Float, position: Float, zoom: Float, shift: (Int) -> Float = { 0f }): Int? {
        val step = pitch * zoom
        if (step <= 0 || y >= bottom(zoom)) return null
        return (0 until count).firstOrNull { (position - shift(it) + (x - width / 2) / step).roundToInt() == it }
    }

    /** Whether a page or its caption, [caption] pixels high, is at a point, and not the room around them. For [shift] see [StripMotion.shift]. */
    fun onCard(x: Float, y: Float, position: Float, zoom: Float, caption: Float, shift: (Int) -> Float = { 0f }): Boolean = y >= top(zoom) - caption && pageAt(x, y, position, zoom, shift) != null

    companion object {
        const val OVERVIEW_ZOOM = 0.6f
        const val GAP_DP = 4

        /** Where a page's edge at [edge] stands once it's scaled about [pivot], which counts from that edge, and moved. */
        fun scaled(edge: Float, pivot: Float, zoom: Float, translation: Float): Float = edge + pivot * (1 - zoom) + translation
    }
}

/** How many pages to add to [position] so that the page nearest it stays put when the pages [before] become [after]. One that went leaves its place to the one on its left, else its right. */
fun <T> reanchor(position: Float, before: List<T>, after: List<T>): Int {
    if (before.isEmpty() || after.isEmpty()) return 0
    val at = position.roundToInt().coerceIn(before.indices)
    val stayed = (at downTo 0).firstOrNull { before[it] in after } ?: (at until before.size).firstOrNull { before[it] in after }
    return (if (stayed == null) 0 else after.indexOf(before[stayed])) - at
}
