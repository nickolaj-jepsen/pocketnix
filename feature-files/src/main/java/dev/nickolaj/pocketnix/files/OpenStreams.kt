package dev.nickolaj.pocketnix.files

import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.agent.AgentStream
import java.util.concurrent.ConcurrentHashMap

/**
 * The streams dialed through [over] that are still open, whichever link they
 * came by, so [closeAll] can end those a link drop left alive.
 */
internal class OpenStreams {
    private val open = ConcurrentHashMap.newKeySet<AgentStream>()

    /** Dials through [dialer] and keeps each stream until it closes. */
    fun over(dialer: AgentDialer) = AgentDialer {
        val s = dialer.dial()
        val tracked = object : AgentStream by s {
            override fun close() {
                open.remove(this)
                s.close()
            }
        }
        open += tracked
        tracked
    }

    /** Closes every stream still open, waking whoever is blocked on one. */
    fun closeAll() {
        for (s in open.toList()) runCatching { s.close() }
    }
}
