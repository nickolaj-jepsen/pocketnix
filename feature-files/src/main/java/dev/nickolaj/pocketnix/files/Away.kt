package dev.nickolaj.pocketnix.files

import dev.nickolaj.pocketnix.core.GuestRecord

/** Says that [guest]'s files can't be reached, and what to do about it before going on [then]. Null for one that isn't in Hosts any more. */
internal fun awayText(guest: GuestRecord?, unset: Boolean = false, then: String = ""): String = when {
    guest == null -> "That host isn't in pocketnix any more."
    guest is GuestRecord.Remote -> "${guest.name} isn't connected. Connect to it in pocketnix$then."
    unset -> "Nothing is running or connected. Open pocketnix first."
    else -> "${guest.name} isn't running. Start it in pocketnix$then."
}
