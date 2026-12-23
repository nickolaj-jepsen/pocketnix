package dev.nickolaj.pocketnix.ui.shell

import dev.nickolaj.pocketnix.core.MenuEntry
import dev.nickolaj.pocketnix.gui.guiMenuEntries
import dev.nickolaj.pocketnix.terminal.terminalMenuEntries
import org.junit.Assert.assertEquals
import org.junit.Test

class ShellMenuTest {
    private val gui = guiMenuEntries(apps = true, windowShown = true, desktop = true)
    private val terminal = terminalMenuEntries(endedTabs = true, agentUp = true, keepScreenOn = false, composerOpen = false)
    private val update = MenuEntry("update", "Update")

    private fun labels(window: List<MenuEntry>?) = shellMenu(window, listOf(update), gui + terminal).map { it.label }

    @Test
    fun theWindowsOwnEntriesComeFirstThenTheAppsWithoutThoseTheShellHasElsewhere() {
        val window = listOf(MenuEntry("Zoom", "Zoom"), MenuEntry("Close", "Close"))
        assertEquals(listOf("Zoom", "Close", "Update", "Desktop", "Reopen ended tabs", "Commands", "Compose", "Keep screen on"), labels(window))
    }

    @Test
    fun theLauncherHasNothingThatActsOnATerminal() {
        assertEquals(listOf("Update", "Desktop", "Reopen ended tabs", "Keep screen on"), labels(null))
    }
}
