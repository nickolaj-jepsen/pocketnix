package dev.nickolaj.pocketnix.ui

import dev.nickolaj.pocketnix.core.Banner
import dev.nickolaj.pocketnix.core.FeatureDialog
import dev.nickolaj.pocketnix.core.FeatureUi
import dev.nickolaj.pocketnix.core.MenuEntry
import dev.nickolaj.pocketnix.core.RequirementPrompt
import dev.nickolaj.pocketnix.core.UndoOffer
import dev.nickolaj.pocketnix.core.WindowFocusRequest
import dev.nickolaj.pocketnix.core.WindowList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

/** How [MainUi] orders each kind across contributors; by default, contributor by contributor. */
class MainUiOrder(
    val banners: (List<Banner>) -> List<Banner> = { it },
    val menu: (List<MenuEntry>) -> List<MenuEntry> = { it }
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

    /** The ⋮ menu's entries, but for those of the window in front: the shell puts the guest's behind a row of their own. */
    val menuEntries: StateFlow<List<MenuEntry>> = union(scope, contributors.map { it.menuEntries }, order.menu)
    val dialogs: StateFlow<List<FeatureDialog>> = union(scope, contributors.map { it.dialogs })
    val requirements: StateFlow<List<RequirementPrompt>> = union(scope, contributors.map { it.requirements })

    /** Each contributor's windows, apart: whether one is missing or gone is for its own list to say. */
    val windows: List<StateFlow<WindowList>> = contributors.map { it.windows }

    /** Each contributor's window focus requests, apart so each keeps its own sequence. */
    val focusRequests: List<StateFlow<WindowFocusRequest?>> = contributors.map { it.focusRequests }

    /** The first contributor's that has one. */
    val undo: StateFlow<UndoOffer?> = combine(contributors.map { it.undo }) { now -> now.firstNotNullOfOrNull { it } }
        .stateIn(scope, SharingStarted.Eagerly, contributors.firstNotNullOfOrNull { it.undo.value })

    private fun <T> union(scope: CoroutineScope, lists: List<StateFlow<List<T>>>, order: (List<T>) -> List<T> = { it }): StateFlow<List<T>> = combine(lists) { now -> order(now.flatMap { it }) }
        .stateIn(scope, SharingStarted.Eagerly, order(lists.flatMap { it.value }))
}
