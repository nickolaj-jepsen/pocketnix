package dev.nickolaj.pocketnix.ui.shell

import dev.nickolaj.pocketnix.core.Origin
import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.WindowKind

/** The strip after [e]. Total: it takes any event in any state, never throws, and has no effects. */
fun Strip.reduce(e: StripEvent): Strip = when (e) {
    is StripEvent.Load -> load(e.host, e.saved)
    is StripEvent.Windows -> if (e.host == host) windows(e) else this
    StripEvent.Held -> copy(held = true)
    is StripEvent.Settled -> if (held) settled(e.at) else this
    is StripEvent.Go -> go(e.to, e.by)
    is StripEvent.Mark -> if (columnOf(e.key) == null || e.key == focusedKey) this else copy(unseen = unseen + e.key)
    is StripEvent.Browse -> copy(from = focus.takeIf { e.on })
    is StripEvent.Landed -> if (held || e.at != focus) this else landed()
    StripEvent.Anew -> anew()
    is StripEvent.Launch -> if (e.id.isEmpty()) this else copy(launches = launches.filterValues { l -> l.moves == moves || columns.any { it.id == l.beside } } + (e.id to Launched(moves, e.beside)))
    is StripEvent.Fullscreen -> copy(fullscreen = if (e.on && columnOf(e.key) != null) fullscreen + e.key else fullscreen - e.key)
}

private fun Strip.load(host: String, saved: SavedStrip?): Strip {
    val known = HashSet<SavedWindow>()
    var next = nextColumn
    var remembered: Place? = null
    val columns = saved?.columns.orEmpty().mapIndexedNotNull { i, c ->
        val (windows, focused) = c.windows.map { w -> w.takeIf { it.id.isNotEmpty() && known.add(it) } }.keep(c.focused)
        if (windows.isEmpty()) return@mapIndexedNotNull null
        val places = windows.map { Place(it.kind, it.id, null) }
        if (i == saved?.focused) remembered = places[focused]
        Column(ColumnId(next++), places, focused, c.width, c.mode)
    }
    return Strip(host, columns, remembered = remembered, from = from?.let { Focus.Launcher }, nextColumn = next)
}

private fun Strip.windows(e: StripEvent.Windows): Strip {
    val seen = e.seen.filter { it.key.host == host && it.key.kind in e.kinds }.distinctBy { it.key }.associateBy { it.key }

    // Windows that went are still there while the new ones are placed, which may stand beside them or replace them.
    fun gone(p: Place) = p.kind in e.kinds && (p.key == null || p.key !in seen)

    val live = columns.flatMap { it.windows }.mapNotNullTo(HashSet()) { it.key }
    var s = places { p -> seen[p.key]?.let { p.copy(saved = it.saved.ifEmpty { p.saved }, app = it.app) } ?: p }
    for (n in seen.values) if (n.key !in live) s = s.arrive(n, e, nextColumn, ::gone)
    s = s.places { p ->
        when {
            !gone(p) -> p
            p.saved.isEmpty() || (e.complete && p.saved !in e.away) -> null
            else -> p.copy(key = null)
        }
    }
    return s.copy(remembered = s.remembered?.takeIf { r -> s.columns.any { c -> c.windows.any { it.isSaved(r.kind, r.saved) } } }).granted()
}

private fun Place.isSaved(kind: WindowKind, saved: String) = saved.isNotEmpty() && this.kind == kind && this.saved == saved

/** Puts the new window [n] of [list] in its place and decides whether it takes the focus. Columns from [batch] on came with it. */
private fun Strip.arrive(n: Seen, list: StripEvent.Windows, batch: Long, gone: (Place) -> Boolean): Strip {
    val back = columns.firstNotNullOfOrNull { c -> c.windows.firstOrNull { it.isSaved(n.key.kind, n.saved) && gone(it) } }
    val from = n.origin as? Origin.Guest
    val placed = if (back != null) {
        places { p -> if (p === back) p.copy(key = n.key, app = n.app, opener = from?.terminal ?: p.opener) else p }
    } else {
        val place = Place(n.key.kind, n.saved, n.key, n.app, from?.terminal.orEmpty())
        copy(columns = columns.toMutableList().apply { add(spotFor(n, list, batch), Column(ColumnId(nextColumn), listOf(place))) }, nextColumn = nextColumn + 1)
    }
    val wasFocused = remembered?.isSaved(n.key.kind, n.saved) == true
    val isNew = back == null
    val takesFocus = wasFocused ||
        when (n.origin) {
            Origin.User -> true
            Origin.First -> focus == Focus.Launcher
            Origin.Restored -> false
            is Origin.Guest -> isNew && list.complete && follows(n, n.origin)
        }
    return when {
        takesFocus -> placed.copy(
            remembered = remembered.takeUnless { wasFocused },
            // What stood in for it until it was here is no page the person was at.
            trail = if (wasFocused) emptyList() else placed.trail
        ).wish(n.key)

        from != null && isNew -> placed.copy(unseen = placed.unseen + n.key)

        else -> placed
    }
}

/** Whether [n], which a guest program opened, belongs to what the person is doing. */
private fun Strip.follows(n: Seen, from: Origin.Guest): Boolean {
    val f = focusedPlace
    return launches[from.launch]?.moves == moves || (f != null && (f.isOf(from.terminal) || f.sameApp(n)))
}

/** Whether it's the terminal with the agent's id [terminal], or a window that one opened. */
private fun Place.isOf(terminal: String) = isSaved(WindowKind.TERMINAL, terminal) || isOpenedBy(terminal)

private fun Place.isOpenedBy(terminal: String) = terminal.isNotEmpty() && opener == terminal

private fun Place.sameApp(n: Seen) = app.isNotEmpty() && app == n.app

/** The index for the column of the new window [n] of [list]. */
private fun Strip.spotFor(n: Seen, list: StripEvent.Windows, batch: Long): Int {
    val opener = (n.origin as? Origin.Guest)?.terminal.orEmpty()
    val terminal = columns.indexOfFirst { c -> c.windows.any { it.isSaved(WindowKind.TERMINAL, opener) } }
    if (terminal >= 0) {
        return after(terminal) { c -> c.windows.any { it.isOpenedBy(opener) } }
    }
    // Nobody asked for one of these just now, so it has nothing to do with the focused one.
    if (n.origin == Origin.Restored) return columns.size
    fun rightOf(i: Int) = after(i) { c -> c.id.n >= batch && c.windows.any { it.sameApp(n) } }
    val beside = (n.origin as? Origin.Guest)?.let { launches[it.launch]?.beside }
    columns.indexOfFirst { it.id == beside }.takeIf { it >= 0 }?.let { return rightOf(it) }
    val from = focusedPlace
    if (from == null || (n.origin != Origin.User && !from.sameApp(n))) return columns.size
    return rightOf(columns.indexOfFirst { Focus.On(it.id) == focus })
}

/** The index right of column [i] and the columns after it that are [with] it; hidden ones between those don't end the row. */
private fun Strip.after(i: Int, with: (Column) -> Boolean): Int {
    var at = i
    for (j in i + 1 until columns.size) {
        if (with(columns[j])) {
            at = j
        } else if (columns[j].current != null) {
            break
        }
    }
    return at + 1
}

private fun Strip.settled(at: Focus): Strip {
    val moved = at in stops && at != focus
    val s = copy(held = false)
    return (if (moved) s.moved().focusOn(at) else s).granted()
}

private fun Strip.go(to: Target, by: By): Strip {
    val key = (to as? Target.Window)?.key
    val stop = when (to) {
        is Target.Window -> columnOf(to.key)?.let { Focus.On(it.id) }
        is Target.Step -> stops.let { it[(it.indexOf(focus) + to.by.toLong()).coerceIn(0, it.size - 1L).toInt()] }
        Target.Launcher -> Focus.Launcher
        Target.LastUsed -> lastUsed
        Target.Back -> before
    }
    if (to == Target.Back && stop != null) return copy(trail = column?.let { trail - it } ?: trail).go(stop, by)
    return go(stop, by, key)
}

private fun Strip.go(stop: Focus?, by: By, key: WindowKey? = null): Strip = when {
    by == By.USER -> moved().copy(held = false).granted().let {
        when {
            key != null -> it.wish(key)
            stop != null -> it.focusOn(stop)
            else -> it
        }
    }

    key != null -> wish(key)

    stop == null -> this

    !held -> focusOn(stop)

    else -> columns.firstOrNull { Focus.On(it.id) == stop }?.current?.key?.let(::wish) ?: this
}

private fun Strip.anew(): Strip {
    // In the overview the focus is only on what's looked at.
    val at = ((from ?: focus) as? Focus.On)?.column
    // The window the notification is for may still be on its way, or never come: until then the person is at a page they can return to.
    return copy(trail = columns.map { it.id }.filter { it == at }, wish = wish?.let { it.copy(anew = it.moves == moves) })
}

private fun Strip.landed(): Strip {
    val at = column ?: return copy(from = null)
    return copy(from = null, recent = listOf(at) + (recent - at), trail = listOf(at) + (trail - at))
}

/** The column with the focus. */
private val Strip.column: ColumnId? get() = (focus as? Focus.On)?.column

private fun Strip.moved() = copy(moves = moves + 1, remembered = null)

/** Focuses window [key], now or once it can be; of two that wait, the later one wins. */
private fun Strip.wish(key: WindowKey): Strip {
    val column = columnOf(key)
    val anew = wish?.let { it.anew && it.key == key && it.moves == moves } == true
    if (!held && column != null) {
        // A wish for a window that isn't here yet outlives this one.
        return copy(
            wish = wish?.takeIf { it.key != key },
            trail = if (anew) emptyList() else trail,
            columns = columns.map { c -> if (c === column) c.copy(focused = c.windows.indexOfFirst { it.key == key }) else c }
        ).focusOn(Focus.On(column.id))
    }
    val old = wish?.key?.takeIf { it != key && columnOf(it) != null && it != focusedKey }
    return copy(wish = Wish(key, moves, anew), unseen = if (old != null) unseen + old else unseen)
}

/** Carries out the wish, or turns one the person has moved away from into an unseen window. */
private fun Strip.granted(): Strip {
    val w = wish ?: return this
    return when {
        columnOf(w.key) == null -> this
        w.moves != moves -> copy(wish = null, unseen = if (w.key == focusedKey) unseen else unseen + w.key)
        held -> this
        else -> wish(w.key)
    }
}

/** Focuses [f], one of [Strip.stops]. */
private fun Strip.focusOn(f: Focus): Strip {
    val s = copy(focus = f)
    return s.focusedKey?.let { s.copy(unseen = s.unseen - it) } ?: s
}

/** Changes every place, drops those [change] makes null, and mends what named them. The focus of a column that went passes to [Strip.before], or in the overview, or without one, to its left, else its right. */
private fun Strip.places(change: (Place) -> Place?): Strip {
    val changed = columns.map { c ->
        val (windows, focused) = c.windows.map(change).keep(c.focused)
        if (windows.isEmpty()) null else c.copy(windows = windows, focused = focused)
    }
    val live = changed.filterNotNull().flatMap { it.windows }.mapNotNullTo(HashSet()) { it.key }
    val s = copy(
        columns = changed.filterNotNull(),
        recent = recent.filter { id -> changed.any { it?.id == id } },
        trail = trail.filter { id -> changed.any { it?.id == id } },
        unseen = unseen.filterTo(LinkedHashSet()) { it in live },
        fullscreen = fullscreen.filterTo(LinkedHashSet()) { it in live }
    )
    if (focus in s.stops) return s.focusOn(focus)
    if (from == null) s.before?.let { return s.focusOn(it) }
    val at = columns.indexOfFirst { Focus.On(it.id) == focus }
    fun shown(i: Int) = changed.getOrNull(i)?.current != null
    val next = (at - 1 downTo 0).firstOrNull(::shown) ?: (at + 1 until changed.size).firstOrNull(::shown)
    return s.focusOn(next?.let { i -> changed[i]?.let { Focus.On(it.id) } } ?: Focus.Launcher)
}

/** The list without its nulls, and the index in it of what was at [focused], or of what was left of that when it went. 0 for an empty list. */
internal fun <T : Any> List<T?>.keep(focused: Int): Pair<List<T>, Int> {
    val kept = filterNotNull()
    val before = take(focused.coerceAtLeast(0)).count { it != null }
    val at = if (getOrNull(focused) != null) before else before - 1
    return kept to at.coerceIn(0, (kept.size - 1).coerceAtLeast(0))
}
