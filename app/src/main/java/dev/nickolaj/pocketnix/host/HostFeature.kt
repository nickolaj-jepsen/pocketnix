package dev.nickolaj.pocketnix.host

import dev.nickolaj.pocketnix.agent.HostState
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.Feature
import dev.nickolaj.pocketnix.core.FeatureHost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** Where the phone's state comes from: [HostMonitor] on the phone. */
interface HostStateSource {
    /** The current state while started, else null. */
    val state: StateFlow<HostState?>

    /** Starts watching; does nothing while started. */
    fun start()

    /** Stops watching and clears [state]; does nothing while stopped. */
    fun stop()
}

/**
 * The phone's state in the guest: [source] is watched while the agent is
 * connected and sent to it as host-state ([HostStateSync]).
 */
class HostFeature(val source: HostStateSource, private val debounceMs: Long = HostStateSync.DEBOUNCE_MS) : Feature {
    override val id = Wire.FEATURE_HOST

    override fun attach(host: FeatureHost, scope: CoroutineScope) {
        source.start()
        scope.launch { HostStateSync(host.control, source.state, debounceMs).run() }
    }

    override fun detach(closeWindows: Boolean) = source.stop()
}
