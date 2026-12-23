package dev.nickolaj.pocketnix.ui.shell

import dev.nickolaj.pocketnix.core.MenuEntry
import dev.nickolaj.pocketnix.gui.MENU_APPS
import dev.nickolaj.pocketnix.gui.MENU_MOVE_OUT
import dev.nickolaj.pocketnix.terminal.MENU_COMMANDS
import dev.nickolaj.pocketnix.terminal.STATUS_COMPOSER

/** The bar's menu: that of the focused [window], null on the launcher, then the app's own [status] buttons and [menu]. */
internal fun shellMenu(window: List<MenuEntry>?, status: List<MenuEntry>, menu: List<MenuEntry>): List<MenuEntry> {
    val left = if (window == null) NEITHER + ONLY_BESIDE_A_TERMINAL else NEITHER
    return window.orEmpty() + (status + menu).filter { it.id !in left }
}

/** The launcher page is the apps' list, and a window's own menu moves it out. */
private val NEITHER = setOf(MENU_APPS, MENU_MOVE_OUT)
private val ONLY_BESIDE_A_TERMINAL = setOf(MENU_COMMANDS, STATUS_COMPOSER)
