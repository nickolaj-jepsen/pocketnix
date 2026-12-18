package dev.nickolaj.pocketnix.service

import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.VmState

/** What the foreground notification says of the active guest, and whether the service stays for it. */
data class VmNotice(
    val text: String,
    /** The active guest can be stopped from the notification. */
    val stoppable: Boolean,
    /** Nothing is left to keep the process for, so the service ends. */
    val off: Boolean,
    /** The stop action's label. */
    val stopLabel: String = "Stop"
)

/**
 * The notice for [guest] in [status]. A local VM counts as behind [guest] if that's a remote and [local] is up, as such a VM
 * dies with the process, so the service stays for it; [localName] names it.
 */
fun vmNotice(guest: GuestRecord, status: GuestStatus, local: VmState, localName: String): VmNotice {
    val remote = guest is GuestRecord.Remote
    val localBehind = remote && local.up()
    val off = status.phase.off
    val text = buildString {
        append(guest.name)
        append(": ")
        append(notificationText(status))
        if (localBehind) append(". $localName is still running")
    }
    return VmNotice(text, stoppable = !off, off = off && !localBehind, stopLabel = if (remote) "Disconnect" else "Stop")
}

/** [status] in the notification's words. */
fun notificationText(status: GuestStatus): String = when (val phase = status.phase) {
    is VmPhase.Running -> status.long
    VmPhase.AgentLate -> if (status.boots) "Still booting and no agent yet: see the console tab" else "The agent can't be reached"
    is VmPhase.Failed -> "Failed: ${phase.message}"
    is VmPhase.Refused -> "The agent refused: ${phase.reason}"
    VmPhase.Stopped, VmPhase.Starting, VmPhase.Booting, VmPhase.Stopping -> status.short
}
