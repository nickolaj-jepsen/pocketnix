package dev.nickolaj.pocketnix.ui.shell

import dev.nickolaj.pocketnix.core.Origin
import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.WindowKind
import dev.nickolaj.pocketnix.core.WindowList

/** Names a column while the app runs; never used for another one, not even after a guest switch. */
@JvmInline
value class ColumnId(val n: Long)

/** How wide a column is. [wire] is its name in the saved strip, so it never changes. */
enum class Width(val wire: String) { FULL("full") }

/** How a column shows its windows. [wire] is its name in the saved strip, so it never changes. */
enum class Mode(val wire: String) { STACK("stack") }

/**
 * A window's place in the strip. [key] is null while the window is away: not known to its feature yet, or shown elsewhere.
 * [saved] and [app] are the [dev.nickolaj.pocketnix.core.WindowEntry]'s.
 */
data class Place(
    val kind: WindowKind,
    val saved: String,
    val key: WindowKey?,
    val app: String = "",
    /** The agent's id of the terminal that opened it; empty for none. */
    val opener: String = ""
)

data class Column(val id: ColumnId, val windows: List<Place>, val focused: Int = 0, val width: Width = Width.FULL, val mode: Mode = Mode.STACK) {
    /** The window that has the focus when the column does: [focused], or the live one nearest it. Null when all are away. */
    val current: Place?
        get() = windows.getOrNull(focused)?.takeIf { it.key != null }
            ?: windows.take(focused).lastOrNull { it.key != null }
            ?: windows.firstOrNull { it.key != null }
}

sealed interface Focus {
    /** The last page, after every column. */
    data object Launcher : Focus

    data class On(val column: ColumnId) : Focus
}

/** A window that is to have the focus once it's there and the strip is at rest, unless the person has moved since [moves]. [anew] is a [StripEvent.Anew] that waits for it. */
data class Wish(val key: WindowKey, val moves: Long, val anew: Boolean = false)

/** A launch the person began at [Strip.moves] [moves], from the overview with page [beside] in the middle, whose right neighbour the window becomes. */
data class Launched(val moves: Long, val beside: ColumnId? = null)

/** One guest's windows, in the order the person sees them. Changed only by [reduce]. */
data class Strip(
    /** The guest's id; empty until [StripStore] has loaded one. */
    val host: String,
    /** With the columns whose windows are all away, which aren't shown but keep their position: see [shown]. */
    val columns: List<Column> = emptyList(),
    val focus: Focus = Focus.Launcher,
    /** The columns the strip has [StripEvent.Landed] on, latest first. One it only passes or shows in the overview doesn't count. */
    val recent: List<ColumnId> = emptyList(),
    /** The columns that Back goes through, latest first. Like [recent], but a Back takes the one it leaves out, so repeated ones come to an end. */
    val trail: List<ColumnId> = emptyList(),
    /** The page the overview was opened from, while it's open. */
    val from: Focus? = null,
    /** The window that had the focus when the strip was saved, until it's back or the person moves. */
    val remembered: Place? = null,
    /** A finger holds the strip, or it still flies from one. */
    val held: Boolean = false,
    val wish: Wish? = null,
    /** How often the person has moved. */
    val moves: Long = 0,
    /** The launches the person began, by their ids: those since the last move, and those that still have the page to stand beside. */
    val launches: Map<String, Launched> = emptyMap(),
    /** Windows that want to be looked at because they opened, or a guest program asked for them, without getting the focus. */
    val unseen: Set<WindowKey> = emptySet(),
    /** Windows that are to have the whole screen while they have the focus. */
    val fullscreen: Set<WindowKey> = emptySet(),
    val nextColumn: Long = 1
) {
    val shown: List<Column> get() = columns.filter { it.current != null }

    /** Everything the strip can rest on, left to right. */
    val stops: List<Focus> get() = shown.map { Focus.On(it.id) } + Focus.Launcher

    /** The window with the focus; null with the launcher in front. */
    val focusedKey: WindowKey? get() = focusedPlace?.key

    val focusedPlace: Place? get() = (focus as? Focus.On)?.let { f -> columns.firstOrNull { it.id == f.column }?.current }

    /** The column that was used before the one with the focus, or before the one the overview was opened from. Null when none is left. */
    val lastUsed: Focus? get() = lastUsed(from ?: focus)

    /** The column that was used before [here]. */
    fun lastUsed(here: Focus): Focus? = recent.map { Focus.On(it) }.firstOrNull { it != here && it in stops }

    /** Where Back goes; null when there's no page to go back to. */
    val before: Focus?
        get() = trail.map { Focus.On(it) }.firstOrNull { it != focus && it in stops }

    /** Where window [key] is; null when it isn't here. */
    fun columnOf(key: WindowKey): Column? = columns.firstOrNull { c -> c.windows.any { it.key == key } }
}

/** What the reducer needs of a [dev.nickolaj.pocketnix.core.WindowEntry]. */
data class Seen(val key: WindowKey, val saved: String, val app: String, val origin: Origin)

sealed interface Target {
    data class Window(val key: WindowKey) : Target

    /** [by] stops to the right, or left when negative; no further than the ends. */
    data class Step(val by: Int) : Target

    data object Launcher : Target

    data object LastUsed : Target

    /** To [Strip.before]. */
    data object Back : Target
}

enum class By { USER, GUEST }

sealed interface StripEvent {
    /** Starts over with [host]'s strip. The windows come with the [Windows] that must follow. */
    data class Load(val host: String, val saved: SavedStrip?) : StripEvent

    /** A [WindowList], whose meaning it has. */
    data class Windows(val host: String, val kinds: Set<WindowKind>, val seen: List<Seen>, val away: Set<String>, val complete: Boolean) : StripEvent

    /** A finger took the strip. */
    data object Held : StripEvent

    /** The strip a finger held came to rest at [at]. Without a hold it changes nothing, so one that comes late can't undo a [Go]. */
    data class Settled(val at: Focus) : StripEvent

    data class Go(val to: Target, val by: By) : StripEvent

    /** Window [key] wants to be looked at, but not at the cost of the page in front. */
    data class Mark(val key: WindowKey) : StripEvent

    /** The person opened the overview, where moving is only looking, or closed it. */
    data class Browse(val on: Boolean) : StripEvent

    /** The strip rests on [at] at full size. */
    data class Landed(val at: Focus) : StripEvent

    /** A notification brought the app forward: Back is to leave it, and not to go to what was used before. */
    data object Anew : StripEvent

    /** The person started an app; its windows carry [id]. [beside] is [Launched.beside]. */
    data class Launch(val id: String, val beside: ColumnId? = null) : StripEvent

    data class Fullscreen(val key: WindowKey, val on: Boolean) : StripEvent
}

fun WindowList.event() = StripEvent.Windows(host, kinds, entries.map { Seen(it.key, it.saved, it.app, it.origin) }, away, complete)
