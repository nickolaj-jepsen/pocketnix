package dev.nickolaj.pocketnix.ui.shell

import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.MenuEntry
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.coreui.MenuAction
import dev.nickolaj.pocketnix.coreui.toAction

/**
 * The bar's menu, in parts with a line between them: what the [bar]'s swipes do, then the entries of the [page] in front,
 * then one row with everything about the guest behind it, and app-wide entries ([MenuEntry.appWide]). [guest] is the guest
 * row's label.
 */
internal fun shellMenu(page: List<MenuEntry>, app: List<MenuEntry>, guest: String, bar: List<MenuEntry> = emptyList()): List<MenuAction> {
    val (whole, its) = app.partition { it.appWide }
    val parts = listOf(bar.map { it.toAction() }, page.map { it.toAction() }, listOf(MenuAction(guest, children = its.map { it.toAction() })) + whole.map { it.toAction() })
    return parts.filter { it.isNotEmpty() }.flatMapIndexed { i, part -> if (i == 0) part else listOf(part.first().under()) + part.drop(1) }
}

private fun MenuAction.under() = MenuAction(label, enabled, children, divided = true, run = run)

/** The guest's row: its [name] and a word or two on its state. */
internal fun guestRow(name: String, status: GuestStatus): String = "$name · " + when (status.phase) {
    // Its host's name says nothing about the state.
    is VmPhase.Running -> "Running"

    // The reason can be long, and is behind the row.
    is VmPhase.Refused -> "Refused"

    else -> status.short
}
