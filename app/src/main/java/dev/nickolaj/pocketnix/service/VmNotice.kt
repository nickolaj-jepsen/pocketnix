package dev.nickolaj.pocketnix.service

import dev.nickolaj.pocketnix.core.GuestRecord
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
 * The notice for [guest] in [phase]. A local VM counts as behind [guest] if that's a remote and [local] is up, as such a VM
 * dies with the process, so the service stays for it; [localName] names it.
 */
fun vmNotice(guest: GuestRecord, phase: VmPhase, local: VmState, localName: String): VmNotice {
    val remote = guest is GuestRecord.Remote
    val localBehind = remote && (local == VmState.Running || local == VmState.Starting)
    val state = notificationText(phase, boots = !remote)
    val text = buildString {
        append(guest.name)
        append(": ")
        append(state)
        if (localBehind) append(". $localName is still running")
    }
    return VmNotice(text, stoppable = !phase.off, off = phase.off && !localBehind, stopLabel = if (remote) "Disconnect" else "Stop")
}

/** [phase] in words. [boots]: it's a guest this phone boots, not one it only connects to. */
fun notificationText(phase: VmPhase, boots: Boolean = true): String = when (phase) {
    is VmPhase.Running -> phase.host?.let { "Running on $it" } ?: "Running"
    VmPhase.Starting -> if (boots) "Starting" else "Connecting"
    VmPhase.Booting -> if (boots) "Booting" else "Waiting for the agent"
    VmPhase.AgentLate -> if (boots) "Still booting and no agent yet: see the console tab" else "The agent can't be reached"
    is VmPhase.Failed -> "Failed: ${phase.message}"
    is VmPhase.Refused -> "The agent refused: ${phase.reason}"
    VmPhase.Stopping -> "Stopping"
    VmPhase.Stopped -> "Stopped"
}
