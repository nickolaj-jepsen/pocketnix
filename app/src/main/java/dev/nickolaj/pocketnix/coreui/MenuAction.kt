package dev.nickolaj.pocketnix.coreui

/** One menu entry: an action, or with [children] a page of them. */
class MenuAction(val label: String, val enabled: Boolean = true, val children: List<MenuAction> = emptyList(), val run: () -> Unit = {})
