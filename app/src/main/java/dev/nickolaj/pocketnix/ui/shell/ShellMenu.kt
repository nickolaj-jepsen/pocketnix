package dev.nickolaj.pocketnix.ui.shell

import dev.nickolaj.pocketnix.MENU_CONSOLE
import dev.nickolaj.pocketnix.MENU_SETTINGS
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.MenuEntry
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.coreui.MenuAction
import dev.nickolaj.pocketnix.coreui.toAction
import dev.nickolaj.pocketnix.gui.MENU_DESKTOP

/**
 * The bar's menu: the entries of the [page] in front, then under a line one row with everything about the guest behind it,
 * and Settings. [app] is [dev.nickolaj.pocketnix.ui.MainUi.menuEntries], and [guest] the row's label. [went] is called after an
 * entry of the guest's that goes to a page.
 */
internal fun shellMenu(page: List<MenuEntry>, app: List<MenuEntry>, guest: String, went: () -> Unit = {}): List<MenuAction> {
    val (whole, its) = app.partition { it.id == MENU_SETTINGS }
    val behind = its.map { e ->
        if (e.id !in TO_A_PAGE) {
            e
        } else {
            e.copy(run = {
                e.run()
                went()
            })
        }
    }
    return page.map { it.toAction() } + MenuAction(guest, children = behind.map { it.toAction() }, divided = page.isNotEmpty()) + whole.map { it.toAction() }
}

/** The guest's row: its [name] and a word or two on its state. */
internal fun guestRow(name: String, status: GuestStatus): String = "$name · " + when (status.phase) {
    // Its host's name says nothing about the state.
    is VmPhase.Running -> "Running"

    // The reason can be long, and is behind the row.
    is VmPhase.Refused -> "Refused"

    else -> status.short
}

private val TO_A_PAGE = setOf(MENU_CONSOLE, MENU_DESKTOP)
