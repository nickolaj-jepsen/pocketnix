package dev.nickolaj.pocketnix.gui

import android.content.ClipData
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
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
 * The guest's GUI windows: [session]'s stream runs while the agent is
 * connected and the guest's config turns GUI on. An agent restart keeps the
 * windows, and the reconnect's replay restores them; a stopped guest or a
 * config that turns GUI off closes them.
 */
class GuiFeature(
    val session: GuiSession,
    /** Asks the compositor for content hashes to check. */
    private val hashes: Knob<Boolean>,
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
    /** A window with focus read Android's clipboard, null when it found it empty. */
    val clipboardSeen: (ClipData?) -> Unit,
    /** The launcher's packages, for a guest the app manages. */
    val managedGuest: ManagedGuest,
    /** Builds its part of the main screen; null for none. */
    uiOf: ((GuiFeature) -> FeatureUi)? = null
) : Feature,
    GuestScoped {
    override val id = Wire.FEATURE_GUI

    override val ui: FeatureUi? by lazy { uiOf?.invoke(this) }

    override val knobs: List<Knob<*>> = listOf(hashes)

    companion object {
        /** The hidden APIs [KeyboardLayouts] reaches: a keyboard's selected layout is InputManager's. */
        val HIDDEN_APIS = listOf("Landroid/hardware/input/", "Landroid/view/InputDevice;")
    }

    init {
        session.selectTab = selectWindow
        scope.launch { session.tabWindows.collect { ws -> windowsChanged(ws.map { it.id }) } }
    }

    override fun attach(host: FeatureHost, scope: CoroutineScope) {
        val config = host.control.config
        scope.launch {
            // On the config's word, not only the link's: a reload can turn GUI on or off with the link up. An agent without the feature has no gui in it.
            config.map { it?.gui?.enable == true }.distinctUntilChanged().collect { on ->
                val dialer = host.dialer
                when {
                    !on -> session.stop(closeWindows = true)

                    dialer != null -> {
                        session.guestRam = guestRamOffered(host.engine.value, GuestRam.mapped)
                        session.start(dialer, host.knobs[hashes])
                    }

                    else -> session.stop(closeWindows = false)
                }
            }
        }
        scope.launch {
            // Only a config the agent sent says anything: none arrives while the VM is off.
            config.map { cfg -> cfg?.let { it.gui?.enable == true } }.distinctUntilChanged().collect { on ->
                if (on != null) session.shortcuts.setLauncherEnabled(on)
            }
        }
        scope.launch { config.map { it?.gui }.distinctUntilChanged().collect { session.config(it) } }
    }

    override fun detach(closeWindows: Boolean) = session.stop(closeWindows)

    override fun guestChanged(guest: GuestRecord) = session.guestChanged()

    override fun guestRemoved(guest: GuestRecord) = session.shortcuts.guestRemoved(guest)
}

/**
 * Whether the compositor may send guest pages: [mapped] guest RAM is the local
 * VM's, which may run behind a guest whose [engine] has none of it.
 */
internal fun guestRamOffered(engine: EngineCapabilities, mapped: Boolean): Boolean = mapped && engine.guestRam != null
