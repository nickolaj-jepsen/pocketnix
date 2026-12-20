package dev.nickolaj.pocketnix.gui

import android.content.ClipData
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.Updates
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.EngineCapabilities
import dev.nickolaj.pocketnix.core.Feature
import dev.nickolaj.pocketnix.core.FeatureHost
import dev.nickolaj.pocketnix.core.FeatureUi
import dev.nickolaj.pocketnix.core.GuestRam
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestScoped
import dev.nickolaj.pocketnix.core.Knob
import java.io.Closeable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** A running terminal tab a guest window can move into: [agentId] is its id in the guest. */
data class WindowTarget(val agentId: String, val title: String)

/** A package of nixpkgs the launcher can offer. */
data class GuestPackage(val attr: String, val version: String, val description: String)

/** The packages matching [search]'s query, best first, at most its limit. */
fun interface PackageSearch {
    fun search(query: String, limit: Int): List<GuestPackage>
}

/** What the launcher offers of a guest the app manages, which is another feature's. */
interface ManagedGuest {
    /** The app's own selections make this guest managed: all there is to go on before the agent sends a config. */
    val hasSelections: Boolean

    /** What turns GUI apps on in a managed guest. */
    val guiSwitch: String

    /** The attributes the user chose to keep. */
    val kept: Set<String>

    /** The package list's search, downloading the list if it isn't here yet; throws if that fails. */
    suspend fun packages(): PackageSearch

    /** Fetches a package to run once; the answer's run says how to start it, or its blocked plan what it would build. */
    suspend fun run(attr: String, allowBuilds: Boolean): Updates

    /** Installs a package and keeps it; the answer's blocked plan says what it would build. */
    suspend fun keep(attr: String, allowBuilds: Boolean): Updates
}

/** What turns GUI apps on in this guest, given whether it's [managed] by the app. */
fun ManagedGuest.switchFor(managed: Boolean): String = if (managed) guiSwitch else MODULE_GUI_SWITCH

/**
 * The guest's GUI: the backend the knob picks among those the agent advertises
 * ([GuiBackends.choose]) is started while the agent is connected and the guest's
 * config turns GUI on. An agent restart keeps the windows, and the reconnect's
 * replay restores them; a stopped guest, a config that turns GUI off or another
 * backend closes them.
 */
class GuiFeature(
    val backends: GuiBackends,
    /** Asks the compositor for content hashes to check. */
    private val hashes: Knob<Boolean>,
    /** The backend the user prefers. */
    private val backendKnob: Knob<String>,
    /** The `wayland` backend offers VIDEO commits, from its next dial. */
    private val videoEncoding: Knob<Boolean>,
    /** Outlives the attaches: the windows a detach closes still leave their tabs. */
    scope: CoroutineScope,
    /** Selects a window's tab in the terminal screen. */
    selectWindow: (Int) -> Unit,
    /** The windows shown as tabs are now these. */
    windowsChanged: (List<Int>) -> Unit,
    /** The terminal tabs a window can move into now. */
    val windowTargets: () -> List<WindowTarget>,
    /** Runs a command in a new terminal tab; false while the agent can't be reached. */
    val runInTab: (String) -> Boolean,
    /** A window gained focus and can read Android's clipboard, null where it's empty. The read shows Android's notice, so only who wants the clip calls it. */
    val windowFocused: (readClipboard: () -> ClipData?) -> Unit,
    /** The launcher's packages, for a guest the app manages. */
    val managedGuest: ManagedGuest,
    /** Builds its part of the main screen; null for none. */
    uiOf: ((GuiFeature) -> FeatureUi)? = null
) : Feature,
    GuestScoped,
    Closeable {
    override val id = Wire.FEATURE_GUI

    override val ui: FeatureUi? by lazy { uiOf?.invoke(this) }

    override val knobs: List<Knob<*>> = listOf(hashes, backendKnob, videoEncoding)

    /** The `wayland` backend, which the launcher and the window activities work with. */
    val session: GuiSession get() = backends.wayland

    /** What shows the GUI now. */
    val backend: GuiBackend get() = backends.active.value

    companion object {
        /** The hidden APIs [KeyboardLayouts] reaches: a keyboard's selected layout is InputManager's. */
        val HIDDEN_APIS = listOf("Landroid/hardware/input/", "Landroid/view/InputDevice;")
    }

    init {
        backends.selectTab = selectWindow
        scope.launch { backends.tabWindows.collect { ws -> windowsChanged(ws.map { it.id }) } }
    }

    override fun attach(host: FeatureHost, scope: CoroutineScope) {
        val config = host.control.config
        scope.launch {
            // On the config's word, not only the link's: a reload can turn GUI on or off with the link up. An agent without the feature has no gui in it.
            combine(
                config.map { it?.gui?.enable == true },
                host.link.filterIsInstance<ControlChannel.Link.Up>(),
                host.knobs.flow(backendKnob),
                host.knobs.flow(videoEncoding)
            ) { on, link, wanted, video ->
                val id = GuiBackends.choose(wanted, link.features)
                // A change of the knob redials, as the hello offers it.
                Triple(on, id, video && id == GuiBackends.WAYLAND)
            }.distinctUntilChanged().collect { (on, id, video) ->
                val before = backend
                val now = backends.activate(id)
                if (before !== now) before.stop(closeWindows = true)
                val dialer = host.dialer
                when {
                    !on -> now.stop(closeWindows = true)

                    dialer != null -> {
                        session.guestRam = guestRamOffered(host.engine.value, GuestRam.mapped)
                        session.videoEncoding = video
                        now.start(dialer, host.knobs[hashes])
                    }

                    else -> now.stop(closeWindows = false)
                }
            }
        }
        scope.launch {
            // Only a config the agent sent says anything: none arrives while the VM is off.
            combine(config.map { cfg -> cfg?.let { it.gui?.enable == true } }, backends.active) { on, active -> on?.let { it && active.launcher != null } }.distinctUntilChanged().collect { on ->
                if (on != null) session.shortcuts.setLauncherEnabled(on)
            }
        }
        scope.launch {
            config.map { it?.gui }.distinctUntilChanged().collect {
                backends.wayland.config(it)
                backends.video.config(it)
            }
        }
    }

    override fun detach(closeWindows: Boolean) = backend.stop(closeWindows)

    override fun guestChanged(guest: GuestRecord) {
        backends.wayland.guestChanged()
        backends.video.guestChanged()
    }

    override fun guestRemoved(guest: GuestRecord) = session.shortcuts.guestRemoved(guest)

    override fun close() = backends.wayland.close()
}

/**
 * Whether the compositor may send guest pages: [mapped] guest RAM is the local
 * VM's, which may run behind a guest whose [engine] has none of it.
 */
internal fun guestRamOffered(engine: EngineCapabilities, mapped: Boolean): Boolean = mapped && engine.guestRam != null
