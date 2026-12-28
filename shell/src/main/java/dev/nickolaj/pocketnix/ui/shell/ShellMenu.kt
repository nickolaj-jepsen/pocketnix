package dev.nickolaj.pocketnix.ui.shell

import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.MenuEntry
import dev.nickolaj.pocketnix.coreui.MenuAction
import dev.nickolaj.pocketnix.coreui.toAction

/**
 * The bar's menu, in parts with a line between them: what the [bar]'s swipes do, then the entries of the [page] in front,
 * then [host], the way to the page of the host in front, null for none, and the app-wide ones of [app] ([MenuEntry.appWide]):
 * its others are on that page.
 */
internal fun shellMenu(page: List<MenuEntry>, app: List<MenuEntry>, host: MenuEntry?, bar: List<MenuEntry> = emptyList()): List<MenuAction> = listOf(bar, page, listOfNotNull(host) + app.filter { it.appWide && !it.scripted })
    .filter { it.isNotEmpty() }
    .map { part -> part.map { it.toAction() } }
    .flatMapIndexed { i, part -> if (i == 0) part else listOf(part.first().under()) + part.drop(1) }

/** The way to the page of the host in front: its [name] and its state. */
internal fun hostEntry(name: String, status: GuestStatus, open: () -> Unit): MenuEntry = MenuEntry("shell.host", "$name · ${status.short}", run = open)
