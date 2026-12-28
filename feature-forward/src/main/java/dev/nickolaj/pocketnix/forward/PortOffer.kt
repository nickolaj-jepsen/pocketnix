package dev.nickolaj.pocketnix.forward

import dev.nickolaj.pocketnix.core.GuestRecord

/** [guest]'s offer of its [port], as the user is told of it. */
data class PortOffer(
    val guest: GuestRecord,
    val port: Int,
    /** Where Allow would forward it; null when no phone port is free. */
    val phonePort: Int?,
    /** Allow opens it on every network of the phone. */
    val lan: Boolean = false,
    /** Why the last Allow didn't get it. */
    val failure: String? = null,
    /** The machine's config wants it forwarded, whether or not anything listens there. */
    val asked: Boolean = false
) {
    val title: String get() = if (asked) "${guest.name} asks for port $port" else "Port $port is open on ${guest.name}"

    /** What Allow does: nobody agrees to one that hasn't said so. */
    val text: String get() = listOfNotNull(
        failure,
        when {
            phonePort == null -> "No phone port is free for it."
            lan -> "Allow opens it on this phone as localhost:$phonePort, and to everyone on your network."
            else -> "Allow opens it on this phone as localhost:$phonePort."
        }
    ).joinToString(" ")

    /** Allow's label; null where it could do nothing. */
    val allow: String? get() = "Allow $port on ${guest.name}".takeIf { phonePort != null }

    fun isOf(guest: String, port: Int): Boolean = this.guest.id == guest && this.port == port
}

/** What the one notification of all offers says. */
internal data class OfferNotice(
    val title: String,
    val text: String,
    /** The offer that can be allowed from it: only one that it says everything about. */
    val allow: PortOffer?
)

internal fun offerNotice(offers: List<PortOffer>): OfferNotice {
    offers.singleOrNull()?.let { return OfferNotice(it.title, it.text, it.takeIf { o -> o.allow != null }) }
    val hosts = offers.groupBy { it.guest.id }.values.map { of -> of.first().guest.name to of.map { it.port }.sorted().joinToString(", ") }
    val names = hosts.joinToString(", ") { it.first }
    return OfferNotice(
        if (offers.any { it.asked }) "$names ${if (hosts.size == 1) "asks" else "ask"} for ${offers.size} ports" else "${offers.size} ports are open on $names",
        if (hosts.size == 1) hosts.single().second else hosts.joinToString("\n") { "${it.first}: ${it.second}" },
        allow = null
    )
}
