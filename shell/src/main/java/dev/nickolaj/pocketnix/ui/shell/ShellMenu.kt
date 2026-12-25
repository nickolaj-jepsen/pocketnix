package dev.nickolaj.pocketnix.ui.shell

import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.MenuEntry
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.coreui.MenuAction
import dev.nickolaj.pocketnix.coreui.toAction

/**
 * The bar's menu: the entries of the [page] in front, then under a line one row with everything about the guest behind it,
 * and app-wide entries ([MenuEntry.appWide]). [guest] is the guest row's label.
 */
internal fun shellMenu(page: List<MenuEntry>, app: List<MenuEntry>, guest: String): List<MenuAction> {
    val (whole, its) = app.partition { it.appWide }
    return page.map { it.toAction() } + MenuAction(guest, children = its.map { it.toAction() }, divided = page.isNotEmpty()) + whole.map { it.toAction() }
}

/** The guest's row: its [name] and a word or two on its state. */
internal fun guestRow(name: String, status: GuestStatus): String = "$name · " + when (status.phase) {
    // Its host's name says nothing about the state.
    is VmPhase.Running -> "Running"

    // The reason can be long, and is behind the row.
    is VmPhase.Refused -> "Refused"

    else -> status.short
}
