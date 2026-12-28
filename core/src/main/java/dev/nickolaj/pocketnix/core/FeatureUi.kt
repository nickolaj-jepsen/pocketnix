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
    val dialogs: StateFlow<List<FeatureDialog>>
    val requirements: StateFlow<List<RequirementPrompt>>

    /** The feature's windows for the strip. */
    val windows: StateFlow<WindowList>

    /** The feature's latest request to focus a window in the strip; null before the first. */
    val focusRequests: StateFlow<WindowFocusRequest?>

    /** What the person did last and can take back for a moment; null for nothing. The feature ends it itself. */
    val undo: StateFlow<UndoOffer?>
}

/** A labelled action; [run] is called on the main thread. One that [copies] is seen by nothing but its button, which says that it did. */
data class UiAction(val label: String, val copies: Boolean, val run: () -> Unit) {
    constructor(label: String, run: () -> Unit) : this(label, copies = false, run)
}

/** Says in [text] what was done, which [undo], called on the main thread, takes back. One that came too late does nothing. */
class UndoOffer(val text: String, val undo: () -> Unit)

/** Visual emphasis of a [Banner]. */
enum class BannerTone { NEUTRAL, ACCENT, ERROR }

/** A message over the main screen; [text] is cut off after [maxLines]. */
data class Banner(
    val id: String,
    val text: String,
    val actions: List<UiAction> = emptyList(),
    val maxLines: Int = Int.MAX_VALUE,
    val tone: BannerTone = BannerTone.NEUTRAL
)

/**
 * An entry in a menu. One with [children], or a [page], opens them as a page of
 * their own instead of calling [run].
 */
data class MenuEntry(
    val id: String,
    val label: String,
    val enabled: Boolean = true,
    val children: List<MenuEntry> = emptyList(),
    /** Shown in the shell's menu; one that isn't is about the host, and on the host's page. */
    val appWide: Boolean = false,
    val checked: Boolean = false,
    /** In place of [children], for those that take work to list: built each time the page opens, on the main thread. */
    val page: (() -> List<MenuEntry>)? = null,
    /** For `pocketnix control menu --main` alone: no menu draws it. */
    val scripted: Boolean = false,
    val run: () -> Unit = {}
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

/** A full-screen sheet that ends with `dismiss`; opened from another, it has a way `back` to that. */
typealias FeatureSheet = (back: (() -> Unit)?, dismiss: () -> Unit) -> FeatureContent
