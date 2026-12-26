package dev.nickolaj.pocketnix.forward

import dev.nickolaj.pocketnix.agent.Forward
import dev.nickolaj.pocketnix.core.GuestRecord
import java.util.concurrent.ConcurrentHashMap

/**
 * Shared phone-port ledger across simultaneously connected guests' [ForwardFeature]s,
 * so auto-picked ports skip ports held by other hosts and bind conflicts name who holds the port.
 */
class PortRegistry {
    private data class Key(val hostPort: Int, val udp: Boolean)

    private val owners = ConcurrentHashMap<Key, GuestRecord>()
    private val byGuest = ConcurrentHashMap<String, Set<Key>>()

    /** Records that [guest] currently listens on [forwards] and releases any ports it stopped holding. */
    @Synchronized
    fun update(guest: GuestRecord, forwards: Collection<Forward>) {
        val prev = byGuest[guest.id].orEmpty()
        val next = forwards.mapTo(HashSet()) { Key(it.hostPort, it.udp) }
        for (k in prev - next) owners.remove(k, guest)
        for (k in next) owners[k] = guest
        if (next.isEmpty()) byGuest.remove(guest.id) else byGuest[guest.id] = next
    }

    /** Releases every port held by [guestId]. */
    @Synchronized
    fun clear(guestId: String) {
        val prev = byGuest.remove(guestId).orEmpty()
        for (k in prev) {
            if (owners[k]?.id == guestId) owners.remove(k)
        }
    }

    /** Phone TCP ports currently held by any guest other than [excludingGuest]. */
    fun takenTcpPorts(excludingGuest: String? = null): Set<Int> = owners.entries
        .filter { (k, g) -> !k.udp && g.id != excludingGuest }
        .mapTo(HashSet()) { (k, _) -> k.hostPort }

    /** The guest currently holding ([hostPort], [udp]) if it isn't [excludingGuest], or null. */
    fun ownerOf(hostPort: Int, udp: Boolean, excludingGuest: String? = null): GuestRecord? = owners[Key(hostPort, udp)]?.takeUnless { it.id == excludingGuest }
}
