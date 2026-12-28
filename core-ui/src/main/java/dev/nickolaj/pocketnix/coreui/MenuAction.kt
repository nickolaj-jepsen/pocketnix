package dev.nickolaj.pocketnix.coreui

import dev.nickolaj.pocketnix.core.MenuEntry

/**
 * One menu entry: an action, or with [children] or a [page] ([MenuEntry.page]) a page of them. [divided] draws a line over
 * it. One that [leaves] opens a screen in place of the menu, and has the arrow that one with a page has.
 */
class MenuAction(
    val label: String,
    val enabled: Boolean = true,
    val children: List<MenuAction> = emptyList(),
    val divided: Boolean = false,
    val checked: Boolean = false,
    val page: (() -> List<MenuAction>)? = null,
    val leaves: Boolean = false,
    val run: () -> Unit = {}
) {
    /** Whether it has a page to [open], rather than something to [run]. */
    val opens: Boolean get() = page != null || children.isNotEmpty()

    /** The entries of its page as they are now. */
    fun open(): List<MenuAction> = page?.invoke() ?: children

    /** This entry with a line over it. */
    fun under(): MenuAction = MenuAction(label, enabled, children, divided = true, checked, page, leaves, run)
}

/** This entry and its pages as a menu shows them; what a throw from [MenuEntry.run] does is the menu's to contain. */
fun MenuEntry.toAction(): MenuAction = MenuAction(label, enabled, children.map { it.toAction() }, checked = checked, page = page?.let { build -> { build().map { it.toAction() } } }, run = run)

/** This action and its pages as a contributed entry, its label for its id. */
fun MenuAction.toEntry(): MenuEntry = MenuEntry(label, label, enabled, children = children.map { it.toEntry() }, checked = checked, page = page?.let { build -> { build().map { it.toEntry() } } }, run = run)
