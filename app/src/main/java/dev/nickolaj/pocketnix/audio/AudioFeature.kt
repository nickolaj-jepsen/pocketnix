package dev.nickolaj.pocketnix.audio

import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.Feature
import dev.nickolaj.pocketnix.core.FeatureHost
import dev.nickolaj.pocketnix.core.Knob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * The guest's sound: [audio] plays the agent's audio stream while the agent
 * is connected and the guest's config turns sound on. [speaker] is the knob
 * that gives the VM its sound device at boot.
 */
class AudioFeature(private val audio: GuestAudio, speaker: Knob<Boolean>) : Feature {
    override val id = Wire.FEATURE_AUDIO

    override val knobs: List<Knob<*>> = listOf(speaker)

    /** Where the stream is. */
    val status: GuestAudio.Status get() = audio.status

    override fun attach(host: FeatureHost, scope: CoroutineScope) {
        scope.launch {
            // On the config's word, not the link's: a reload can bring sound with the link up. An agent without the feature has no audio in it.
            host.control.config.map { it?.audio == true }.distinctUntilChanged().collect { on ->
                val dialer = host.dialer
                if (on && dialer != null) audio.start(dialer) else audio.stop()
            }
        }
    }

    override fun detach(closeWindows: Boolean) = audio.stop()
}
