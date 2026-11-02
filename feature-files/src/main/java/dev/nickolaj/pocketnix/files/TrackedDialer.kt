package dev.nickolaj.pocketnix.files

import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.agent.AgentStream
import java.util.concurrent.ConcurrentHashMap

/** Dials through [dialer] and keeps each stream until it closes, so [closeAll] can end those still open. */
internal class TrackedDialer(private val dialer: AgentDialer) : AgentDialer {
    private val open = ConcurrentHashMap.newKeySet<AgentStream>()

    override fun dial(): AgentStream {
        val s = dialer.dial()
        val tracked = object : AgentStream by s {
            override fun close() {
                open.remove(this)
                s.close()
            }
        }
        open += tracked
        return tracked
    }

    /** Closes every stream still open, waking whoever is blocked on one. */
    fun closeAll() {
        for (s in open.toList()) runCatching { s.close() }
    }
}
