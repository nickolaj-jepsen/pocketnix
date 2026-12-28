package dev.nickolaj.pocketnix.service

import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.vmproc.HostNoticeParcel

/** What the foreground notification says of the hosts, and whether the service stays for them. */
data class VmNotice(
    val title: String,
    /** A line for each host, and for what the app does by itself; empty where [title] has it all. */
    val text: String,
    val stops: List<HostStop>,
    /** Nothing is left to keep the process for, so the service ends. */
    val off: Boolean
)

/** The button [label], which stops host [id]. */
data class HostStop(val id: String, val label: String)

/** A host as the notification has it: [watched] is the state of a machine that's watched, with what that brings. */
data class NoticeHost(val id: String, val name: String, val status: GuestStatus, val watched: String? = null) {
    val line: String get() = "$name · ${watched ?: status.line}"
}

/**
 * The notice for the hosts that are [up] and need this process, which one that keeps itself doesn't: it has a notice of its
 * own ([hostNotice]). Its buttons stop the phone's VM and the machine in [front], or the only one. The service stays for the
 * [watched] ones too, for [work] on the disk of the VM, which is off for that, and for [job], which the app runs there by
 * itself ([dev.nickolaj.pocketnix.JobRunner.hold]). [vmName] names the VM where it isn't [up].
 */
fun vmNotice(up: List<NoticeHost>, front: String, vmName: String, watched: List<NoticeHost> = emptyList(), work: String? = null, job: String? = null): VmNotice {
    val (vms, machines) = up.partition { it.status.boots }
    val running = job?.let { "Running the $it" }
    val lines = (up + watched).map { it.line } + listOfNotNull(work?.let { "$vmName · $it" }, running?.let { "$it on $vmName" })
    val told = lines.size == 1 && up.any { it.status.line == it.status.short }
    return VmNotice(
        title = stateOf(vms, machines) ?: work ?: running ?: if (watched.isEmpty()) vmName else "Notifications from ${watched.joinToString { it.name }}",
        text = if (told) "" else lines.joinToString("\n"),
        stops = vms.map { HostStop(it.id, STOP_VM) } + listOfNotNull(machines.firstOrNull { it.id == front } ?: machines.singleOrNull()).map { HostStop(it.id, "Disconnect ${it.name}") },
        off = up.isEmpty() && watched.isEmpty() && work == null && job == null
    )
}

private const val STOP_VM = "Stop VM"

/** "VM running, connected to laptop", or null with nothing up. */
private fun stateOf(vms: List<NoticeHost>, machines: List<NoticeHost>): String? {
    val (connected, others) = machines.partition { it.status.phase is VmPhase.Running }
    val states = vms.map { "VM ${it.status.short.lowercase()}" } +
        listOfNotNull(connected.takeIf { it.isNotEmpty() }?.let { "connected to ${it.joinToString { m -> m.name }}" }) +
        others.map { "${it.name} ${it.status.short.lowercase()}" }
    // Not a host's name, which has its own spelling.
    return states.joinToString().replaceFirst(Regex("^connected to "), "Connected to ").ifEmpty { null }
}

/** The notice of the [local] VM in its own process, whichever guest is in front. [wake] is the line on what keeps the phone awake for it. */
internal fun hostNotice(local: GuestRecord, status: GuestStatus, wake: String? = null): HostNoticeParcel {
    val notice = vmNotice(listOf(NoticeHost(local.id, local.name, status)), front = local.id, vmName = local.name)
    return HostNoticeParcel().also {
        it.title = notice.title
        it.text = notice.text
        it.name = local.name
        it.stop = notice.stops.single().label.takeIf { !status.phase.off }
        it.wake = wake
    }
}

/** What the VM's own process shows: the app's [notice] or, without the app to give one, what's still true of the guest [name]. */
internal fun hostText(notice: HostNoticeParcel?, name: String?, wake: String?): String {
    val text = notice?.text ?: name?.let { "$it: running. Open pocketnix to reconnect" } ?: "The VM is starting"
    return keeperText(text, wake)
}

/** The [notice]'s text, over the line on what keeps the phone awake ([wake]). */
internal fun keeperText(notice: String, wake: String?): String = listOfNotNull(notice.ifEmpty { null }, wake).joinToString("\n")
