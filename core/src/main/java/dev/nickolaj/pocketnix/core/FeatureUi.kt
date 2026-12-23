package dev.nickolaj.pocketnix.core

import kotlinx.coroutines.flow.StateFlow

/**
 * A feature's contributions to the main screen. The main screen renders the
 * union over the app's features, attached or not, since much of it shows while
 * no guest runs: a feature drops a contribution when what it shows ends, on a
 * detach or otherwise. Each list is the feature's current state; ids are unique
 * within their kind across features.
 */
interface FeatureUi {
    val banners: StateFlow<List<Banner>>
    val menuEntries: StateFlow<List<MenuEntry>>
    val tabEntries: StateFlow<List<TabEntry>>
    val dialogs: StateFlow<List<FeatureDialog>>
    val requirements: StateFlow<List<RequirementPrompt>>

    /** The feature's windows for the shell's strip. */
    val windows: StateFlow<WindowList>
}

/** A labelled action; [run] is called on the main thread. */
data class UiAction(val label: String, val run: () -> Unit)

/** A message strip above the tabs; [text] is cut off after [maxLines]. */
data class Banner(
    val id: String,
    val text: String,
    val actions: List<UiAction> = emptyList(),
    val maxLines: Int = Int.MAX_VALUE
)

/** Where the main screen shows a [MenuEntry]. */
enum class MenuPlacement {
    /** The main ⋮ menu. */
    MENU,

    /** A button in the status bar. */
    STATUS_BAR
}

/**
 * An entry in a menu. One with [children] opens them as a page of their own
 * instead of calling [run]; children's [placement] is ignored.
 */
data class MenuEntry(
    val id: String,
    val label: String,
    val enabled: Boolean = true,
    val placement: MenuPlacement = MenuPlacement.MENU,
    val children: List<MenuEntry> = emptyList(),
    val run: () -> Unit = {}
)

/**
 * A tab in the tab strip: a terminal, a guest window, the console. The
 * feature draws its [content] and contributes its tab menu. At most one entry
 * across the features is [selected].
 */
data class TabEntry(
    val id: String,
    val title: String,
    val content: FeatureContent,
    /** The tab's menu, read each time it opens. */
    val menu: () -> List<MenuEntry> = { emptyList() },
    /** A glyph before [title]; empty for none. */
    val mark: String = "",
    /** What [mark] means, for a screen reader. */
    val markDescription: String = "",
    val selected: Boolean = false,
    /** Closes the tab, or asks first; null when it can't be closed. */
    val close: (() -> Unit)? = null,
    val select: () -> Unit
)

/** A dialog the feature wants shown until [dismiss]; [content] is drawn by `:core-ui`. */
data class FeatureDialog(val id: String, val content: FeatureContent, val dismiss: () -> Unit)

/**
 * An unmet [Requirement] with the feature's prompt to fix it. [content], when
 * set, is an inline form drawn after [text] and [fix]. The screen scrolls the
 * prompts as one, so it mustn't scroll vertically itself: unbounded height throws there.
 */
data class RequirementPrompt(
    val requirement: Requirement,
    val text: String,
    val fix: UiAction?,
    val content: FeatureContent? = null
)

/**
 * Opaque UI content. `:core` has no Compose; `:core-ui` defines the
 * composable implementation and draws it.
 */
interface FeatureContent
