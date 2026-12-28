package dev.nickolaj.pocketnix.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** A [FeatureUi] that contributes nothing; a feature overrides the kinds it has. */
open class NoFeatureUi : FeatureUi {
    override val banners: StateFlow<List<Banner>> = MutableStateFlow(emptyList())
    override val menuEntries: StateFlow<List<MenuEntry>> = MutableStateFlow(emptyList())
    override val dialogs: StateFlow<List<FeatureDialog>> = MutableStateFlow(emptyList())
    override val requirements: StateFlow<List<RequirementPrompt>> = MutableStateFlow(emptyList())
    override val windows: StateFlow<WindowList> = MutableStateFlow(WindowList())
    override val focusRequests: StateFlow<WindowFocusRequest?> = MutableStateFlow(null)
    override val undo: StateFlow<UndoOffer?> = MutableStateFlow(null)
}

/** The monotonic stream of a feature's [WindowFocusRequest]s, backing [FeatureUi.focusRequests]. */
class WindowFocusRequests {
    private val _flow = MutableStateFlow<WindowFocusRequest?>(null)
    val flow: StateFlow<WindowFocusRequest?> = _flow.asStateFlow()

    fun request(key: WindowKey, byGuest: Boolean = false, types: Boolean = false, fromLauncher: Boolean = false) {
        _flow.update { WindowFocusRequest((it?.seq ?: 0) + 1, key, byGuest, types, fromLauncher) }
    }
}

/** The dialogs a feature has open: the state behind [FeatureUi.dialogs]. Each id shows at most once. */
class OpenDialogs {
    private val _list = MutableStateFlow<List<FeatureDialog>>(emptyList())
    val list: StateFlow<List<FeatureDialog>> = _list.asStateFlow()

    /** Shows the dialog [id], or replaces it; [content] gets what closes it. */
    fun show(id: String, content: (dismiss: () -> Unit) -> FeatureContent) {
        val dismiss = { _list.update { open -> open.filter { it.id != id } } }
        val dialog = FeatureDialog(id, content(dismiss), dismiss)
        _list.update { open -> open.filter { it.id != id } + dialog }
    }

    /** Closes them all. */
    fun close() {
        _list.value = emptyList()
    }
}
