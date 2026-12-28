package dev.nickolaj.pocketnix.coreui

import dev.nickolaj.pocketnix.core.MenuEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MenuActionTest {
    @Test
    fun aPageIsBuiltEachTimeItOpensAndNotBefore() {
        var links = listOf("a")
        var built = 0
        val entry = MenuEntry(
            "links",
            "Links",
            page = {
                built++
                links.map { MenuEntry(it, it) }
            }
        )
        val action = entry.toAction().toEntry().toAction().under()
        assertTrue(action.opens)
        assertEquals("built by nothing but the opening", 0, built)
        assertEquals(listOf("a"), action.open().map { it.label })
        links = listOf("b", "c")
        assertEquals(listOf("b", "c"), action.open().map { it.label })
    }

    @Test
    fun anEntryWithChildrenOpensThemAndOneWithoutRuns() {
        assertEquals(listOf("child"), MenuAction("page", children = listOf(MenuAction("child"))).open().map { it.label })
        assertFalse(MenuAction("action").opens)
    }
}
