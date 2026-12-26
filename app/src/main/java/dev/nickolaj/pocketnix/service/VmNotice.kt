package dev.nickolaj.pocketnix.service

import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.vmproc.HostNoticeParcel

/** What the foreground notification says of the active guest, and whether the service stays for it. */
data class VmNotice(
    val text: String,
    /** The active guest is up and this service's to keep, so its notification can stop it. */
    val stoppable: Boolean,
    /** Nothing is left to keep the process for, so the service ends. */
    val off: Boolean,
    /** The stop action's label. */
    val stopLabel: String = "Stop"
)

/**
 * The notice for [guest] in [status]. A local VM counts as behind [guest] if that's a remote and [local] is up, as such a VM
 * dies with the process, so the service stays for it; [localName] names it. With [localKeepsItself] the VM's own process
 * keeps it and has a notice of its own ([hostNotice]), and this one leaves it out. [work] is what the app does on the
 * disk of the [guest] it has stopped for that: the service stays for it, and there's nothing to stop. [watching] names
 * the machines whose watches the service stays for too, with every guest stopped. [job] is what the app runs in the local
 * guest by itself ([dev.nickolaj.pocketnix.JobRunner.hold]), for which the service stays in any case.
 */
fun vmNotice(
    guest: GuestRecord,
    status: GuestStatus,
    local: VmState,
    localName: String,
    localKeepsItself: Boolean = false,
    work: String? = null,
    watching: List<String> = emptyList(),
    job: String? = null,
    othersConnected: List<String> = emptyList()
): VmNotice {
    if (work != null) return VmNotice("${guest.name}: $work", stoppable = false, off = false)
    val remote = guest is GuestRecord.Remote
    val localBehind = remote && local.up() && !localKeepsItself
    val off = status.phase.off || (!remote && localKeepsItself)
    val watches = "Watching ${watching.joinToString()}".takeIf { watching.isNotEmpty() }
    val others = "Also connected: ${othersConnected.joinToString()}".takeIf { othersConnected.isNotEmpty() }
    val running = job?.let { "Running the $it" }
    val text = listOfNotNull(
        // Its own notification says it already.
        "${guest.name}: ${notificationText(status)}".takeIf { remote || !localKeepsItself || (watches == null && running == null && others == null) },
        "$localName is still running".takeIf { localBehind && running == null },
        others,
        running?.let { if (remote) "$it on $localName" else it },
        watches
    ).joinToString(". ")
    return VmNotice(text, stoppable = !off, off = off && !localBehind && others == null && watches == null && running == null, stopLabel = if (remote) "Disconnect" else "Stop")
}

/**
 * The notice of a local VM in its own process: [status]'s words while [local] is the [active] guest, and else only that it
 * runs, as [status] and Stop are the active guest's. [wake] is the line on what keeps the phone awake for it.
 */
internal fun hostNotice(local: GuestRecord, status: GuestStatus, active: Boolean, wake: String? = null) = HostNoticeParcel().also {
    it.text = "${local.name}: ${if (active) notificationText(status) else "still running"}"
    it.name = local.name
    it.stoppable = active && !status.phase.off
    it.wake = wake
}

/** What the VM's own process shows: the app's [notice] or, without the app to give one, what's still true of the guest [name]. */
internal fun hostText(notice: HostNoticeParcel?, name: String?, wake: String?): String {
    val text = notice?.text ?: name?.let { "$it: running. Open pocketnix to reconnect" } ?: "The VM is starting"
    return if (wake == null) text else "$text\n$wake"
}

/** [status] in the notification's words. */
fun notificationText(status: GuestStatus): String = when (val phase = status.phase) {
    is VmPhase.Running -> status.long
    VmPhase.AgentLate -> if (status.boots) "Still booting and no agent yet: see the console" else "The agent can't be reached"
    is VmPhase.Failed -> "Failed: ${phase.message}"
    is VmPhase.Refused -> "The agent refused: ${phase.reason}"
    VmPhase.Stopped, VmPhase.Starting, VmPhase.Booting, VmPhase.Stopping -> status.short
}
