package dev.nickolaj.pocketnix.ui.shell

import dev.nickolaj.pocketnix.core.FeatureContent
import dev.nickolaj.pocketnix.core.Origin
import dev.nickolaj.pocketnix.core.WindowEntry
import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.WindowKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BarStateTest {
    private fun key(id: String) = WindowKey("phone", WindowKind.WINDOW, id)

    private fun entry(id: String, title: String = "Title of $id", attention: Boolean = false) = key(id) to WindowEntry(key(id), id, "app.$id", title, Origin.User, attention, object : FeatureContent {})

    private fun strip(vararg ids: String, focus: Focus = Focus.Launcher, unseen: Set<WindowKey> = emptySet()) = Strip("phone", ids.mapIndexed { i, id -> Column(ColumnId(i.toLong()), listOf(Place(WindowKind.WINDOW, id, key(id)))) }, focus, unseen = unseen)

    private fun on(n: Long) = Focus.On(ColumnId(n))

    @Test
    fun theTitleIsTheFocusedWindowsOrItsAppsWithoutOne() {
        val entries = mapOf(entry("a"), entry("b", title = ""))
        assertEquals(BarState("Title of a", pages = 3, at = 0), barState(strip("a", "b", focus = on(0)), entries, overview = false))
        assertEquals("app.b", barState(strip("a", "b", focus = on(1)), entries, overview = false).title)
    }

    @Test
    fun theLauncherIsTheLastPage() {
        assertEquals(BarState("Launcher", pages = 2, at = 1), barState(strip("a"), mapOf(entry("a")), overview = false))
    }

    @Test
    fun theOverviewCountsItsPages() {
        assertEquals("2 pages", barState(strip("a"), mapOf(entry("a")), overview = true).title)
        assertEquals("1 page", barState(strip(), emptyMap(), overview = true).title)
    }

    @Test
    fun aWindowThatIsUnseenOrAsksForAttentionIsWanted() {
        val entries = mapOf(entry("a"), entry("b", attention = true), entry("c"))
        val s = strip("a", "b", "c", focus = on(0), unseen = setOf(key("c")))
        assertEquals(mapOf(1 to "Title of b", 2 to "Title of c"), barState(s, entries, overview = false).wants)
    }

    @Test
    fun theFocusedWindowIsNotWanted() {
        assertEquals(emptyMap<Int, String>(), barState(strip("a", focus = on(0)), mapOf(entry("a", attention = true)), overview = false).wants)
    }

    @Test
    fun theOverviewsButtonSaysWhereItGoes() {
        val s = strip("a", "b", focus = on(0)).copy(recent = listOf(ColumnId(0), ColumnId(1)))
        val entries = mapOf(entry("a"), entry("b"))
        assertEquals("Overview", overviewLabel(barState(s, entries, overview = false)))
        assertEquals("Last used window", overviewLabel(barState(s, entries, overview = true)))
        assertEquals("Close overview", overviewLabel(barState(s.copy(recent = listOf(ColumnId(0))), entries, overview = true)))
    }

    @Test
    fun fewPagesAllHaveATick() {
        assertEquals(Ticks(first = 0, count = 5), ticks(5, 4, setOf(1)))
        assertEquals(Ticks(first = 0, count = 9), ticks(9, 8, emptySet()))
    }

    @Test
    fun ofManyPagesNineAroundTheFocusHaveATick() {
        assertEquals(Ticks(first = 6, count = 9), ticks(20, 10, emptySet()))
        assertEquals(Ticks(first = 0, count = 9), ticks(20, 2, emptySet()))
        assertEquals(Ticks(first = 11, count = 9), ticks(20, 19, emptySet()))
    }

    @Test
    fun aWantedPagePastTheTicksIsADotAtItsEndTheNearestOne() {
        assertEquals(Ticks(first = 6, count = 9, before = 5, after = 15), ticks(20, 10, setOf(1, 5, 6, 14, 15, 19)))
    }

    @Test
    fun theFocusedTickIsWider() {
        assertEquals(listOf(TickSpot(0, 0f, 12f), TickSpot(1, 17f, 26f), TickSpot(2, 48f, 12f)), ticks(3, 1, emptySet()).spots(1))
    }

    @Test
    fun aDotStandsBeforeTheTicksItIsPast() {
        val spots = ticks(20, 10, setOf(2)).spots(10)
        assertEquals(TickSpot(2, 0f, 8f, end = true), spots.first())
        assertEquals(TickSpot(6, 13f, 12f), spots[1])
    }

    @Test
    fun aTapGoesToTheNearestTick() {
        val spots = ticks(3, 1, emptySet()).spots(1)
        assertEquals(0, spots.pageAt(6f))
        assertEquals(0, spots.pageAt(-10f))
        assertEquals(1, spots.pageAt(15f))
        assertEquals(2, spots.pageAt(60f))
        assertEquals(2, spots.pageAt(71f))
        assertNull(spots.pageAt(80f))
        assertNull(spots.pageAt(-13f))
    }
}
