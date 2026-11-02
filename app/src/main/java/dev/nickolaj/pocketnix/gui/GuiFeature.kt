package dev.nickolaj.pocketnix.gui

import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.Feature
import dev.nickolaj.pocketnix.core.FeatureHost
import dev.nickolaj.pocketnix.core.Knob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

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
    windowsChanged: (List<Int>) -> Unit
) : Feature {
    override val id = Wire.FEATURE_GUI

    override val knobs: List<Knob<*>> = listOf(hashes)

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
                    dialer != null -> session.start(dialer, host.knobs[hashes])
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
}
