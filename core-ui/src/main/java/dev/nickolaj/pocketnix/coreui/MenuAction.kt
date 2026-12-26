package dev.nickolaj.pocketnix.coreui

import dev.nickolaj.pocketnix.core.MenuEntry

/** One menu entry: an action, or with [children] a page of them. [divided] draws a line over it. */
class MenuAction(
    val label: String,
    val enabled: Boolean = true,
    val children: List<MenuAction> = emptyList(),
    val divided: Boolean = false,
    val checked: Boolean = false,
    val run: () -> Unit = {}
)

/** This entry and its pages as a menu shows them; what a throw from [MenuEntry.run] does is the menu's to contain. */
fun MenuEntry.toAction(): MenuAction = MenuAction(label, enabled, children.map { it.toAction() }, checked = checked, run = run)

/** This action and its pages as a contributed entry, its label for its id. */
fun MenuAction.toEntry(): MenuEntry = MenuEntry(label, label, enabled, children = children.map { it.toEntry() }, checked = checked, run = run)
