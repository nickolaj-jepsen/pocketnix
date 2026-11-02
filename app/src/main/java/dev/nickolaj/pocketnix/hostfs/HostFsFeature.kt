package dev.nickolaj.pocketnix.hostfs

import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.Feature
import dev.nickolaj.pocketnix.core.FeatureHost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Android folders mounted in the guest: [links] shares [folders] with the
 * agent while it is connected, again whenever they change.
 */
class HostFsFeature(private val folders: StateFlow<List<SharedFolder>>, val links: HostFolderLinks) : Feature {
    override val id = Wire.FEATURE_HOST_FS

    override fun attach(host: FeatureHost, scope: CoroutineScope) {
        val up = host.link.value as? ControlChannel.Link.Up ?: return
        val dialer = host.dialer ?: return
        scope.launch { folders.collectLatest { links.share(up, dialer, it) } }
    }

    // The cancelled share closed the streams; a stopped guest's open files go too.
    override fun detach(closeWindows: Boolean) {
        if (closeWindows) links.closeServers()
    }

    override fun dump(): List<String> = listOf("hostfs folders=${folders.value.size} error=${links.error.value}")
}
