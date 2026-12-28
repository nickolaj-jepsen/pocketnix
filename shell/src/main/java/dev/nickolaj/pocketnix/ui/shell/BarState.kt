package dev.nickolaj.pocketnix.ui.shell

import dev.nickolaj.pocketnix.core.Light
import dev.nickolaj.pocketnix.core.WindowEntry
import dev.nickolaj.pocketnix.core.WindowKey

/** What the bar shows. Pages are indexes in [Strip.stops]. */
data class BarState(
    val title: String,
    val pages: Int,
    /** The page with the focus. */
    val at: Int,
    /** The pages with a window that wants to be looked at, and that window's title. */
    val wants: Map<Int, String> = emptyMap(),
    val overview: Boolean = false,
    /** There is a page that was used before, on this host or another. */
    val lastUsed: Boolean = false,
    /** That page's title while the list of the pages is open, as a tap on the title goes there then. */
    val swap: String? = null,
    /** The focused host's name, to stand beside the title; null unless it's one of several that are [stacked]. */
    val host: String? = null,
    /** [host]'s state. */
    val light: Light = Light.OFF
)

/** [entries] are the live windows' of [strip], and [lastUsed] is the title of the page that was used before. */
fun barState(
    strip: Strip,
    entries: Map<WindowKey, WindowEntry>,
    overview: Boolean,
    list: Boolean = false,
    lastUsed: String? = strip.lastUsed?.let { pageTitle(entries[strip.keyAt(it)]) },
    host: String? = null,
    light: Light = Light.OFF
): BarState {
    val stops = strip.stops
    val wants = strip.shown.withIndex().mapNotNull { (i, column) -> wanted(strip, entries, column)?.let { i to pageTitle(entries[it]) } }
    return BarState(
        title = if (overview) stops.size.let { if (it == 1) "1 page" else "$it pages" } else strip.focusedKey?.let { pageTitle(entries[it]) } ?: PageHolder.LAUNCHER_TITLE,
        pages = stops.size,
        at = stops.indexOf(strip.focus).coerceAtLeast(0),
        wants = wants.toMap(),
        overview = overview,
        lastUsed = lastUsed != null,
        swap = lastUsed.takeIf { list },
        host = host,
        light = light
    )
}

/**
 * What a [host]'s name gets of the [room] it shares with the page's [title], all as widths in one unit. Where both don't
 * fit, it gives way to the title down to a share of the room, and goes where that is less than [least].
 */
internal fun hostRoom(room: Int, host: Int, title: Int, least: Int): Int = minOf(host, maxOf(room - title, room * 2 / 5)).takeIf { it >= minOf(host, least) } ?: 0

internal fun pageTitle(entry: WindowEntry?): String = entry?.let { it.title.ifEmpty { it.app } }.orEmpty()

/** The window of [column] that wants to be looked at, if any: never the one with the focus. */
internal fun wanted(strip: Strip, entries: Map<WindowKey, WindowEntry>, column: Column): WindowKey? = column.windows.mapNotNull { it.key }.firstOrNull { it != strip.focusedKey && (it in strip.unseen || entries[it]?.attention == true) }

/** The ticks there is room for: [count] pages from [first] on, and the nearest page past either end that wants to be looked at. */
data class Ticks(val first: Int, val count: Int, val before: Int? = null, val after: Int? = null)

/** The ticks around page [at] of [pages], [most] of them. */
fun ticks(pages: Int, at: Int, wants: Set<Int>, most: Int = MAX_TICKS): Ticks {
    val count = pages.coerceIn(0, most)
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

/** As many of the bar's ticks as [room] dp has place for, with at least the one of the page with the focus. */
fun BarState.spots(room: Float): List<TickSpot> {
    val fewer = (MAX_TICKS downTo 1).asSequence().map { ticks(pages, at, wants.keys, most = it).spots(at) }
    return fewer.firstOrNull { spots -> spots.lastOrNull().let { it == null || it.left + it.width <= room } } ?: fewer.last()
}

private const val TICK = 12f
private const val TICK_FOCUSED = 26f
private const val TICK_GAP = 5f

/** How wide a dot that asks for attention is. */
const val TICK_DOT = 8f
