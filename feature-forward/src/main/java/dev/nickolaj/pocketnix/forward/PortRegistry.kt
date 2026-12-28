package dev.nickolaj.pocketnix.forward

import dev.nickolaj.pocketnix.agent.Forward
import dev.nickolaj.pocketnix.core.GuestRecord
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Shared phone-port ledger across simultaneously connected guests' [ForwardFeature]s,
 * so auto-picked ports skip ports held by other hosts, bind conflicts name who holds the port
 * and no two offers name one port.
 */
class PortRegistry {
    data class PhonePort(val port: Int, val udp: Boolean)

    private val _owners = MutableStateFlow<Map<PhonePort, GuestRecord>>(emptyMap())

    /** Who listens on each phone port. */
    val owners: StateFlow<Map<PhonePort, GuestRecord>> = _owners.asStateFlow()

    // What each guest's open offers name: by guest port and where the phone port was looked for from.
    private val promised = HashMap<String, Map<Pair<Int, Int>, Int>>()

    /** Records that [guest] currently listens on [forwards] and releases any ports it stopped holding. */
    fun update(guest: GuestRecord, forwards: Collection<Forward>) = _owners.update { owners ->
        owners.filterValues { it.id != guest.id } + forwards.associate { PhonePort(it.hostPort, it.udp) to guest }
    }

    /** Releases every port held by [guestId] or named by its offers. */
    @Synchronized
    fun clear(guestId: String) {
        promised -= guestId
        _owners.update { owners -> owners.filterValues { it.id != guestId } }
    }

    /**
     * The phone port that each of [guest]'s open [offers] is to name, by guest port, without those that no phone port is
     * free for. An offer keeps the one it has while that's free, and none has another's. [taken] are the guest's own. Blocks.
     */
    @Synchronized
    fun promise(guest: String, offers: Collection<ForwardOffers.Offer>, taken: Set<Int>): Map<Int, Int> {
        val others = taken + takenTcpPorts(guest) + (promised - guest).values.flatMap { it.values }
        val open = offers.associateBy { it.port to it.phoneFrom }
        val mine = promised[guest].orEmpty().filterKeys { it in open }.toMutableMap()
        for ((key, o) in open) {
            val had = mine.remove(key)
            pickPhonePort(had ?: o.phoneFrom, o.lan, others + mine.values)?.let { mine[key] = it }
        }
        promised[guest] = mine
        return mine.mapKeys { (key, _) -> key.first }
    }

    /** Phone TCP ports currently held by any guest other than [excludingGuest]. */
    fun takenTcpPorts(excludingGuest: String? = null): Set<Int> = owners.value
        .filter { (p, g) -> !p.udp && g.id != excludingGuest }
        .mapTo(HashSet()) { (p, _) -> p.port }

    /** The guest currently holding ([hostPort], [udp]) if it isn't [excludingGuest], or null. */
    fun ownerOf(hostPort: Int, udp: Boolean, excludingGuest: String? = null): GuestRecord? = owners.value[PhonePort(hostPort, udp)]?.takeUnless { it.id == excludingGuest }
}
