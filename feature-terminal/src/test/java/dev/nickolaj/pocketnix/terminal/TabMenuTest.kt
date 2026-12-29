package dev.nickolaj.pocketnix.terminal

import dev.nickolaj.pocketnix.core.MenuEntry
import org.junit.Assert.assertEquals
import org.junit.Test

class TabMenuTest {
    private val tools = listOf(MenuEntry("tool", "A tool"))

    private fun menu(again: Again? = null, profile: String? = null, canOpen: Boolean = true, reopen: () -> Unit = {}) = tabMenu(
        again,
        profile,
        canOpen,
        paste = pasteEntry(true) {},
        links = linksEntry({ emptyList() }) {},
        tools = tools,
        reset = resetEntry(erases = true) {},
        reopen = reopen,
        newTerminal = {},
        rename = {},
        shareTranscript = {}
    )

    private fun List<MenuEntry>.labels() = map { it.label }

    private fun List<MenuEntry>.entry(label: String) = single { it.label == label }

    @Test
    fun aRunningTerminalsMenuHasTheMostUsedFirstAndTheRestBehindMore() {
        assertEquals(listOf("New terminal", "Paste", "Open link…", "A tool", "More"), menu().labels())
        assertEquals(listOf("Rename…", "Share transcript", "Reset and clear"), menu().entry("More").children.labels())
    }

    @Test
    fun aNewTerminalOfAnotherProfileThanTheDefaultNamesIt() {
        assertEquals("New terminal (claude)", menu(profile = "claude").first().label)
    }

    @Test
    fun anEndedTerminalsWayBackComesFirst() {
        var reopened = 0
        for ((again, label) in listOf(Again.NEW to "Start again", Again.CONTINUED to "Try again")) {
            val first = menu(again, reopen = { reopened++ }).first()
            assertEquals(label, first.label)
            first.run()
        }
        assertEquals(2, reopened)
    }

    @Test
    fun theConsoleHasNoneOfASessionsEntries() {
        assertEquals(listOf("Share transcript", "A tool"), consoleMenu(tools) {}.labels())
    }

    @Test
    fun withoutTheAgentAnEndedTerminalStartsAgainButNoNewOneOpens() {
        val items = menu(Again.NEW, canOpen = false)
        assertEquals(true, items.entry("Start again").enabled)
        assertEquals(false, items.entry("New terminal").enabled)
        assertEquals(true, items.entry("More").children.entry("Rename…").enabled)
    }

    @Test
    fun aThrowingActionDoesNotEscape() {
        menu(Again.NEW, reopen = { throw IllegalStateException("boom") }).entry("Start again").run()
    }
}
