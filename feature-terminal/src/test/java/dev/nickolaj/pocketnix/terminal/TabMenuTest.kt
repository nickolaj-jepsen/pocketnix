package dev.nickolaj.pocketnix.terminal

import dev.nickolaj.pocketnix.core.MenuEntry
import org.junit.Assert.assertEquals
import org.junit.Test

class TabMenuTest {
    private fun menu(console: Boolean = false, ended: Boolean = false, canOpen: Boolean = true, reopen: () -> Unit = {}) = tabMenu(console, ended, canOpen, rename = {}, newTab = {}, shareTranscript = {}, reopen = reopen)

    private fun List<MenuEntry>.labels() = map { it.label }.toSet()

    private fun List<MenuEntry>.entry(label: String) = single { it.label == label }

    @Test
    fun aRunningTabCanBeRenamedSharedOrJoinedByANewOne() {
        assertEquals(setOf("Rename…", "New tab", "Share transcript"), menu().labels())
    }

    @Test
    fun anEndedTabCanBeReopened() {
        var reopened = false
        val items = menu(ended = true, reopen = { reopened = true })
        assertEquals(setOf("Reopen", "Rename…", "New tab", "Share transcript"), items.labels())
        items.entry("Reopen").run()
        assertEquals(true, reopened)
    }

    @Test
    fun theConsoleOnlyShares() {
        assertEquals(setOf("Share transcript"), menu(console = true).labels())
    }

    @Test
    fun withoutTheAgentNothingOpens() {
        val items = menu(ended = true, canOpen = false)
        assertEquals(false, items.entry("Reopen").enabled)
        assertEquals(false, items.entry("New tab").enabled)
        assertEquals(true, items.entry("Rename…").enabled)
    }

    @Test
    fun aThrowingActionDoesNotEscape() {
        menu(ended = true, reopen = { throw IllegalStateException("boom") }).entry("Reopen").run()
    }
}
