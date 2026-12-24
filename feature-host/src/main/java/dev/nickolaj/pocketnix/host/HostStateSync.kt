package dev.nickolaj.pocketnix.host

import android.util.Log
import dev.nickolaj.pocketnix.agent.AgentException
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.HostState
import dev.nickolaj.pocketnix.agent.Wire
import java.io.IOException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.withContext

/**
 * Sends the phone's [state] to the agent: on every connect, then each change
 * once it has held for [debounceMs], but a new theme at once and alone, since
 * the user is there to see it. The agent forgets it with the stream.
 * An agent that refuses host-state (an older one) isn't asked again on that
 * connection.
 */
class HostStateSync(
    private val control: ControlChannel,
    private val state: StateFlow<HostState?>,
    private val debounceMs: Long = DEBOUNCE_MS
) {
    suspend fun run() {
        control.link.collectLatest { link ->
            if (link !is ControlChannel.Link.Up) return@collectLatest
            var sent: HostState? = null
            var refused = false

            // A newer state waits for this answer rather than cancelling it: a refusal must count.
            suspend fun send(st: HostState) = withContext(NonCancellable) {
                try {
                    control.call(st.request())
                    sent = st
                } catch (e: AgentException) {
                    // Only an older agent's refusal is for good; any other waits for the next state.
                    if (e.code == Wire.CODE_UNKNOWN_REQUEST) {
                        Log.i(TAG, "the agent takes no host state: ${e.message}")
                        refused = true
                    } else {
                        Log.w(TAG, "host-state refused: ${e.message}")
                    }
                } catch (e: IOException) {
                    // The stream is down; its reconnect sends again.
                    Log.w(TAG, "host-state: ${e.message}")
                }
            }
            state.filterNotNull().collectLatest { st ->
                val last = sent
                if (last != null && !refused && st.dark != last.dark) send(last.copy(dark = st.dark))
                if (refused || st == sent) return@collectLatest
                if (sent != null) delay(debounceMs)
                send(st)
            }
        }
    }

    companion object {
        /** How long a changed state must hold before it is sent: a network handover is a burst. */
        const val DEBOUNCE_MS = 2_000L
        private const val TAG = "HostStateSync"
    }
}
