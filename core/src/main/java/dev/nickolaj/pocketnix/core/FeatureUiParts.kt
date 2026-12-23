package dev.nickolaj.pocketnix.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** A [FeatureUi] that contributes nothing; a feature overrides the kinds it has. */
open class NoFeatureUi : FeatureUi {
    override val banners: StateFlow<List<Banner>> = MutableStateFlow(emptyList())
    override val menuEntries: StateFlow<List<MenuEntry>> = MutableStateFlow(emptyList())
    override val tabEntries: StateFlow<List<TabEntry>> = MutableStateFlow(emptyList())
    override val dialogs: StateFlow<List<FeatureDialog>> = MutableStateFlow(emptyList())
    override val requirements: StateFlow<List<RequirementPrompt>> = MutableStateFlow(emptyList())
    override val windows: StateFlow<WindowList> = MutableStateFlow(WindowList())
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
}
