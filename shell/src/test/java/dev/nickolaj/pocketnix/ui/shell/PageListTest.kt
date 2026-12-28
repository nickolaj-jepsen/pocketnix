package dev.nickolaj.pocketnix.ui.shell

import dev.nickolaj.pocketnix.core.FeatureContent
import dev.nickolaj.pocketnix.core.Origin
import dev.nickolaj.pocketnix.core.WindowEntry
import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.WindowKind
import org.junit.Assert.assertEquals
import org.junit.Test

class PageListTest {
    private fun key(id: String) = WindowKey("phone", WindowKind.WINDOW, id)

    private fun entry(id: String, title: String = "Title of $id", attention: Boolean = false, closes: Boolean = true, onMonitor: Boolean = false) = key(id) to WindowEntry(key(id), id, "app.$id", title, Origin.User, attention, object : FeatureContent {}, close = if (closes) ({}) else null, onMonitor = onMonitor)

    private fun column(n: Long, vararg windows: Place) = Column(ColumnId(n), windows.toList())

    private fun place(id: String, live: Boolean = true) = Place(WindowKind.WINDOW, id, key(id).takeIf { live })

    private fun on(n: Long) = Focus.On(ColumnId(n))

    private val strip = Strip("phone", listOf(column(4, place("a")), column(2, place("b")), column(7, place("c"))), on(2), unseen = setOf(key("c")))

    @Test
    fun thePagesStandInTheirOrderInTheStripWithoutTheLauncher() {
        val rows = pageRows(strip, mapOf(entry("a"), entry("b", title = ""), entry("c")))
        assertEquals(listOf(on(4) to "Title of a", on(2) to "app.b", on(7) to "Title of c"), rows.map { it.at to it.title })
        assertEquals("app.a", rows[0].app)
    }

    @Test
    fun theCurrentPageAndThoseThatWantAttentionAreMarked() {
        val rows = pageRows(strip, mapOf(entry("a", attention = true), entry("b", attention = true), entry("c")))
        assertEquals(listOf(false, true, false), rows.map { it.current })
        assertEquals("the current one is being looked at", listOf(true, false, true), rows.map { it.wants })
        assertEquals("nothing is with the launcher in front", listOf(false, false, false), pageRows(strip.copy(focus = Focus.Launcher), emptyMap()).map { it.current })
    }

    @Test
    fun aRowSaysWhatItsMarksShow() {
        val rows = pageRows(strip, mapOf(entry("a", attention = true, onMonitor = true), entry("b", onMonitor = true), entry("c")))
        assertEquals(listOf(true, true, false), rows.map { it.onMonitor })
        assertEquals(listOf("On the monitor, Wants attention", "On the monitor", "Wants attention"), rows.map { it.state })
        assertEquals("", pageRows(strip, mapOf(entry("a")))[0].state)
    }

    @Test
    fun theLastUsedPageIsMarked() {
        val rows = pageRows(strip.copy(recent = listOf(ColumnId(2), ColumnId(7), ColumnId(4))), mapOf(entry("a"), entry("b"), entry("c")))
        assertEquals(listOf(false, false, true), rows.map { it.lastUsed })
        assertEquals("Last used, Wants attention", rows[2].state)
    }

    @Test
    fun onlyAWindowThatCanCloseOffersIt() {
        assertEquals(listOf(true, false, false), pageRows(strip, mapOf(entry("a"), entry("b", closes = false))).map { it.closes })
    }

    @Test
    fun theListOpensWithTheCurrentPageInView() {
        assertEquals("two before it", 5, firstRow(current = 7, room = 700f))
        assertEquals("room for two rows", 7, firstRow(current = 7, room = 190f))
        assertEquals("room for three", 6, firstRow(current = 7, room = 240f))
        assertEquals(0, firstRow(current = 1, room = 700f))
        assertEquals("the launcher is in front", 0, firstRow(current = -1, room = 700f))
    }

    /** Room for three rows and a bit, without them. */
    @Test
    fun theRowsAroundThePagesTakeTheirRoom() {
        assertEquals("the hosts", 7, firstRow(current = 7, room = 240f, hosts = true))
        assertEquals("the ended terminals", 7, firstRow(current = 7, room = 240f, ended = true))
        assertEquals("both, of room for five", 6, firstRow(current = 7, room = 335f, hosts = true, ended = true))
    }

    @Test
    fun aWindowThatIsAwayHasNoRow() {
        val s = strip.copy(columns = listOf(column(4, place("a", live = false)), column(2, place("b"))))
        assertEquals(listOf(key("b")), pageRows(s, mapOf(entry("b"))).map { it.key })
    }
}
