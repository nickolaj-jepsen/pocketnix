package dev.nickolaj.pocketnix.ui.shell

import dev.nickolaj.pocketnix.core.WindowEntry
import dev.nickolaj.pocketnix.core.WindowKey
import kotlin.math.abs

/** What the bar shows. Pages are indexes in [Strip.stops]. */
data class BarState(
    val title: String,
    val pages: Int,
    /** The page with the focus. */
    val at: Int,
    /** The pages with a window that wants to be looked at, and that window's title. */
    val wants: Map<Int, String> = emptyMap(),
    val overview: Boolean = false,
    /** There is a window that was used before: [Strip.lastUsed]. */
    val lastUsed: Boolean = false
)

/** [entries] are the live windows' of [strip]. */
fun barState(strip: Strip, entries: Map<WindowKey, WindowEntry>, overview: Boolean): BarState {
    fun title(key: WindowKey) = entries[key]?.let { it.title.ifEmpty { it.app } }.orEmpty()
    val stops = strip.stops
    val wants = strip.shown.withIndex().mapNotNull { (i, column) ->
        val key = column.windows.mapNotNull { it.key }.firstOrNull { it != strip.focusedKey && (it in strip.unseen || entries[it]?.attention == true) }
        key?.let { i to title(it) }
    }
    return BarState(
        title = if (overview) stops.size.let { if (it == 1) "1 page" else "$it pages" } else strip.focusedKey?.let(::title) ?: PageHolder.LAUNCHER_TITLE,
        pages = stops.size,
        at = stops.indexOf(strip.focus).coerceAtLeast(0),
        wants = wants.toMap(),
        overview = overview,
        lastUsed = strip.lastUsed != null
    )
}

/** The ticks there is room for: [count] pages from [first] on, and the nearest page past either end that wants to be looked at. */
data class Ticks(val first: Int, val count: Int, val before: Int? = null, val after: Int? = null)

/** The ticks around page [at] of [pages]. */
fun ticks(pages: Int, at: Int, wants: Set<Int>): Ticks {
    val count = pages.coerceIn(0, MAX_TICKS)
    val first = (at - count / 2).coerceIn(0, pages.coerceAtLeast(0) - count)
    return Ticks(first, count, wants.filter { it < first }.maxOrNull(), wants.filter { it >= first + count }.minOrNull())
}

private const val MAX_TICKS = 9

/** Where the tick of [page] is drawn, in dp from the row's left. [end] is a dot for a page past the ticks. */
data class TickSpot(val page: Int, val left: Float, val width: Float, val end: Boolean = false)

/** The row's ticks from left to right, with the one of page [at] the widest. */
fun Ticks.spots(at: Int): List<TickSpot> = buildList {
    fun put(page: Int, width: Float, end: Boolean = false) = add(TickSpot(page, lastOrNull()?.let { it.left + it.width + TICK_GAP } ?: 0f, width, end))
    before?.let { put(it, TICK_DOT, end = true) }
    for (page in first until first + count) put(page, if (page == at) TICK_FOCUSED else TICK)
    after?.let { put(it, TICK_DOT, end = true) }
}

/** The page whose tick is nearest a tap at [x] dp; null for one beside the row. */
fun List<TickSpot>.pageAt(x: Float): Int? {
    fun away(s: TickSpot) = maxOf(s.left - x, x - s.left - s.width, 0f)
    return minWithOrNull(compareBy(::away, { abs(it.left + it.width / 2 - x) }))?.takeIf { away(it) <= TICK_REACH }?.page
}

private const val TICK = 12f
private const val TICK_FOCUSED = 26f
private const val TICK_GAP = 5f

/** How wide a dot that asks for attention is. */
const val TICK_DOT = 8f

/** How far past the row's ends a tap still means the last tick. */
private const val TICK_REACH = 12f
