package dev.nickolaj.pocketnix.ui

import dev.nickolaj.pocketnix.core.Banner
import dev.nickolaj.pocketnix.core.FeatureDialog
import dev.nickolaj.pocketnix.core.FeatureUi
import dev.nickolaj.pocketnix.core.MenuEntry
import dev.nickolaj.pocketnix.core.MenuPlacement
import dev.nickolaj.pocketnix.core.RequirementPrompt
import dev.nickolaj.pocketnix.core.TabEntry
import dev.nickolaj.pocketnix.core.WindowList
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.MenuAction
import dev.nickolaj.pocketnix.coreui.toAction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/** How [MainUi] orders each kind across contributors; by default, contributor by contributor. */
class MainUiOrder(
    val banners: (List<Banner>) -> List<Banner> = { it },
    val menu: (List<MenuEntry>) -> List<MenuEntry> = { it },
    val tabs: (List<TabEntry>) -> List<TabEntry> = { it }
)

/**
 * [list] sorted by where [key] of each stands in [order]; what [order] doesn't
 * name goes last, and equal keys keep their order.
 */
fun <T> ranked(list: List<T>, order: List<String>, key: (T) -> String): List<T> = list.sortedBy { e -> order.indexOf(key(e)).takeIf { it >= 0 } ?: order.size }

/**
 * The main screen's state, a plain holder outliving the activity: the union of
 * what [contributors] show now. Each contributor's lists are its own state, so
 * what's here follows them: a feature empties a list on detach, or keeps what
 * outlives its link, as tabs do.
 */
class MainUi(scope: CoroutineScope, contributors: List<FeatureUi>, order: MainUiOrder = MainUiOrder()) {
    val banners: StateFlow<List<Banner>> = union(scope, contributors.map { it.banners }, order.banners)
    private val entries = union(scope, contributors.map { it.menuEntries }, order.menu)

    /** The ⋮ menu's entries. */
    val menuEntries: StateFlow<List<MenuEntry>> = entries.part(scope, MenuPlacement.MENU)

    /** The status bar's buttons. */
    val statusEntries: StateFlow<List<MenuEntry>> = entries.part(scope, MenuPlacement.STATUS_BAR)
    val tabEntries: StateFlow<List<TabEntry>> = union(scope, contributors.map { it.tabEntries }, order.tabs)
    val dialogs: StateFlow<List<FeatureDialog>> = union(scope, contributors.map { it.dialogs })
    val requirements: StateFlow<List<RequirementPrompt>> = union(scope, contributors.map { it.requirements })

    /** Each contributor's windows, apart: whether one is missing or gone is for its own list to say. */
    val windows: List<StateFlow<WindowList>> = contributors.map { it.windows }

    /** The ⋮ menu now, for a menu to show; choosing an entry calls [run] on it, inside [guard]. */
    fun menu(run: (MenuEntry) -> Unit = { it.run() }): List<MenuAction> = menuEntries.value.map { e -> MenuAction(e.label, e.enabled, e.children.map { it.toAction() }) { guard("menu: ${e.label}") { run(e) } } }

    private fun <T> union(scope: CoroutineScope, lists: List<StateFlow<List<T>>>, order: (List<T>) -> List<T> = { it }): StateFlow<List<T>> = combine(lists) { now -> order(now.flatMap { it }) }
        .stateIn(scope, SharingStarted.Eagerly, order(lists.flatMap { it.value }))

    private fun StateFlow<List<MenuEntry>>.part(scope: CoroutineScope, placement: MenuPlacement): StateFlow<List<MenuEntry>> = map { list -> list.filter { it.placement == placement } }
        .stateIn(scope, SharingStarted.Eagerly, value.filter { it.placement == placement })
}
