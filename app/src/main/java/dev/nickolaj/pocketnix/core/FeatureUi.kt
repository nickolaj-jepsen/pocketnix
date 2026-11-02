package dev.nickolaj.pocketnix.core

import kotlinx.coroutines.flow.StateFlow

/**
 * A feature's contributions to the main screen. The main screen renders the
 * union over attached features, and a contribution disappears when its
 * feature detaches. Each list is the feature's current state; ids are unique
 * within their kind across features.
 */
interface FeatureUi {
    val banners: StateFlow<List<Banner>>
    val menuEntries: StateFlow<List<MenuEntry>>
    val tabEntries: StateFlow<List<TabEntry>>
    val dialogs: StateFlow<List<FeatureDialog>>
    val requirements: StateFlow<List<RequirementPrompt>>
}

/** A labelled action; [run] is called on the main thread. */
data class UiAction(val label: String, val run: () -> Unit)

/** A message strip above the tabs. */
data class Banner(val id: String, val text: String, val actions: List<UiAction> = emptyList())

/** An entry in the main ⋮ menu. */
data class MenuEntry(val id: String, val label: String, val enabled: Boolean = true, val run: () -> Unit)

/**
 * A tab in the tab strip: a terminal, a guest window, the console. The
 * feature draws its [content] and contributes its tab menu.
 */
data class TabEntry(
    val id: String,
    val title: String,
    val content: FeatureContent,
    val menu: List<MenuEntry> = emptyList(),
    val select: () -> Unit
)

/** A dialog the feature wants shown until [dismiss]; [content] is drawn by `:core-ui`. */
data class FeatureDialog(val id: String, val content: FeatureContent, val dismiss: () -> Unit)

/** An unmet [Requirement] with the feature's prompt to fix it. */
data class RequirementPrompt(val requirement: Requirement, val text: String, val fix: UiAction?)

/**
 * Opaque UI content. `:core` has no Compose; `:core-ui` defines the
 * composable implementation and draws it.
 */
interface FeatureContent
