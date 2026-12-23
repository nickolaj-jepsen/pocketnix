package dev.nickolaj.pocketnix.gui

import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.agent.serves
import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.WindowKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

/** The GUI backends this app has, and which one shows the active guest's GUI. A stopped backend has no windows. */
class GuiBackends(val wayland: GuiSession, val video: GuiBackend, scope: CoroutineScope) {
    private val _active = MutableStateFlow<GuiBackend>(wayland)

    /** The backend [GuiFeature] last chose; `wayland` before it has. */
    val active: StateFlow<GuiBackend> = _active.asStateFlow()

    /** The windows shown as tabs, of whichever backend has any. */
    val tabWindows: StateFlow<List<WindowTab>> = combine(wayland.tabWindows, video.tabWindows) { w, v -> w + v }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** Selects a window's tab in the terminal screen. */
    var selectTab: (Int) -> Unit
        get() = wayland.selectTab
        set(v) {
            wayland.selectTab = v
            video.selectTab = v
        }

    /** The strip's name for window [id], as [selectTab] has it; null for one that isn't in the main screen. */
    fun keyOf(id: Int): WindowKey? = active.value.tabWindows.value.firstOrNull { it.id == id }?.key

    /** The window the strip knows as [key], as the terminal's tabs have it; 0 for one that isn't in the main screen. */
    fun windowOf(key: WindowKey): Int = of(key.kind).tabWindows.value.firstOrNull { it.key == key }?.id ?: 0

    /** The user takes window [key] in or out of full screen; its page tells the strip. Main thread only. */
    fun setFullscreen(key: WindowKey, on: Boolean) = windowOf(key).let { if (it != 0) of(key.kind).setFullscreen(it, on) }

    /** The backend that has the windows of [kind]. */
    internal fun of(kind: WindowKind): GuiBackend = if (kind == WindowKind.DESKTOP) video else wayland

    /** Makes the backend named [id] the active one, and returns it. */
    fun activate(id: String): GuiBackend = (if (id == VIDEO) video else wayland).also { _active.value = it }

    companion object {
        // go/internal/protocol's Backend* (the values of `gui.backends`) have the same names.
        const val WAYLAND = "wayland"
        const val VIDEO = "video"
        val IDS = listOf(WAYLAND, VIDEO)

        /**
         * The backend for a guest whose agent has [features] (null: a legacy
         * agent's): [wanted], the `gui.backend` knob, if the agent advertises
         * it; else `wayland`, or `video` on a guest that advertises only that.
         */
        fun choose(wanted: String, features: Map<String, Int>?): String {
            val video = features.serves(Wire.FEATURE_VIDEO)
            val wayland = features.serves(Wire.FEATURE_GUI)
            return if (video && (wanted == VIDEO || !wayland)) VIDEO else WAYLAND
        }

        /** Whether a guest with [features] gives the knob a choice; with none seen yet, it may. */
        fun offersChoice(features: Map<String, Int>?): Boolean = features == null || (features.serves(Wire.FEATURE_VIDEO) && features.serves(Wire.FEATURE_GUI))
    }
}
