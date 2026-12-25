package dev.nickolaj.pocketnix.ui.shell

import dev.nickolaj.pocketnix.core.Origin
import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.WindowKind
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Random events in random states, few enough names that they meet. */
class StripInvariantsTest {
    @Test
    fun noEventBreaksTheStrip() {
        for (seed in 0 until SEEDS) {
            val r = Random(seed)
            var s = Strip("a")
            for (n in 0 until EVENTS) {
                val e = r.event(s)
                val next = try {
                    s.reduce(e)
                } catch (t: Throwable) {
                    throw AssertionError("seed $seed, event $n: $e in $s", t)
                }
                val where = "seed $seed, event $n: $e in $s gave $next"
                check(where, next)
                if (e is StripEvent.Windows) {
                    assertEquals(where, next, next.reduce(e))
                    if (e.host != s.host) assertEquals(where, s, next)
                }
                if (e !is StripEvent.Load) assertTrue(where, next.moves >= s.moves && next.nextColumn >= s.nextColumn)
                s = next
            }
        }
    }

    private fun check(where: String, s: Strip) {
        val places = s.columns.flatMap { it.windows }
        val keys = places.mapNotNull { it.key }
        assertTrue(where, s.columns.none { it.windows.isEmpty() })
        assertTrue(where, s.columns.all { it.focused in it.windows.indices })
        assertEquals(where, s.columns.size, s.columns.distinctBy { it.id }.size)
        assertTrue(where, s.columns.all { it.id.n < s.nextColumn })
        assertEquals(where, keys.size, keys.toSet().size)
        assertTrue(where, places.all { p -> p.key?.let { it.host == s.host && it.kind == p.kind } != false })
        assertTrue(where, s.focus in s.stops)
        assertTrue(where, s.lastUsed != (s.from ?: s.focus) && s.lastUsed?.let { it in s.stops } != false)
        assertTrue(where, keys.containsAll(s.unseen) && s.focusedKey !in s.unseen)
        assertTrue(where, keys.containsAll(s.fullscreen))
        assertTrue(where, s.recent.all { id -> s.columns.any { it.id == id } })
        assertTrue(where, s.trail.all { id -> s.columns.any { it.id == id } })
        assertEquals(where, s.trail.size, s.trail.toSet().size)
        assertTrue(where, s.before != s.focus && s.before?.let { it in s.stops } != false)
        assertTrue(where, backs(s, land = false) <= s.columns.size && backs(s, land = true) <= s.columns.size)
        assertTrue(where, s.held || s.wish == null || s.wish?.key !in keys)
        assertTrue(where, s.remembered == null || s.moves == 0L)
        val saved = s.saved()
        assertEquals(where, saved, StripFile.parse(StripFile.format(saved)))
    }

    /** How many Backs change the page before one leaves the app, when each lands first or none does. */
    private fun backs(from: Strip, land: Boolean): Int {
        var s = from
        var n = 0
        while (s.before != null && n <= from.columns.size) {
            s = s.reduce(StripEvent.Go(Target.Back, By.USER))
            if (land) s = s.reduce(StripEvent.Landed(s.focus))
            n++
        }
        return n
    }

    private fun Random.event(s: Strip): StripEvent = when (nextInt(16)) {
        0 -> if (nextInt(8) == 0) StripEvent.Load(host(), savedStrip()) else StripEvent.Held
        1, 2, 3, 4 -> windows()
        5 -> StripEvent.Held
        6, 7 -> StripEvent.Settled(if (nextBoolean()) s.stops.random(this) else focus())
        8, 9 -> StripEvent.Go(target(), By.entries.random(this))
        10 -> StripEvent.Launch(id())
        11 -> StripEvent.Browse(nextBoolean())
        12 -> StripEvent.Landed(if (nextBoolean()) s.focus else focus())
        13 -> StripEvent.Anew
        14 -> StripEvent.Mark(key())
        else -> StripEvent.Fullscreen(key(), nextBoolean())
    }

    private fun Random.windows() = StripEvent.Windows(
        host(),
        if (nextInt(4) == 0) WindowKind.entries.filterTo(HashSet()) { nextBoolean() } else setOf(WindowKind.entries.random(this)),
        List(nextInt(5)) { Seen(key(), id(), id(), origin()) },
        List(nextInt(3)) { id() }.toSet(),
        nextBoolean()
    )

    private fun Random.origin() = when (nextInt(5)) {
        0 -> Origin.User
        1 -> Origin.First
        2 -> Origin.Restored
        else -> Origin.Guest(id(), id())
    }

    private fun Random.target() = when (nextInt(6)) {
        0 -> Target.Step(listOf(-1, 1, 3, Int.MIN_VALUE, Int.MAX_VALUE).random(this))
        1 -> Target.Launcher
        2 -> Target.LastUsed
        3 -> Target.Back
        else -> Target.Window(key())
    }

    private fun Random.savedStrip() = if (nextInt(4) == 0) null else SavedStrip(List(nextInt(4)) { SavedColumn(List(nextInt(3)) { SavedWindow(WindowKind.entries.random(this), id()) }, nextInt(-1, 4)) }, nextInt(-1, 5))

    private fun Random.focus() = if (nextInt(4) == 0) Focus.Launcher else Focus.On(ColumnId(nextLong(0, 30)))

    private fun Random.host() = if (nextInt(8) == 0) "b" else "a"

    private fun Random.key() = WindowKey(host(), WindowKind.entries.random(this), "k${nextInt(4)}")

    private fun Random.id() = if (nextInt(4) == 0) "" else "s${nextInt(4)}"

    private companion object {
        const val SEEDS = 300
        const val EVENTS = 80
    }
}
