package dev.nickolaj.pocketnix.ui

import dev.nickolaj.pocketnix.ACTION_CONSOLE
import dev.nickolaj.pocketnix.BANNER_HOST_KEY
import dev.nickolaj.pocketnix.Checkpoints
import dev.nickolaj.pocketnix.JobRunner
import dev.nickolaj.pocketnix.KnobRegistry
import dev.nickolaj.pocketnix.KnobRow
import dev.nickolaj.pocketnix.MENU_CHECKPOINT
import dev.nickolaj.pocketnix.MENU_CONSOLE
import dev.nickolaj.pocketnix.MENU_RESTART_BOOT_MENU
import dev.nickolaj.pocketnix.MENU_START_BOOT_MENU
import dev.nickolaj.pocketnix.MENU_STATUS
import dev.nickolaj.pocketnix.agent.Updates
import dev.nickolaj.pocketnix.core.Banner
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.Light
import dev.nickolaj.pocketnix.core.MenuEntry
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.peerText
import dev.nickolaj.pocketnix.coreui.megabytes
import dev.nickolaj.pocketnix.gui.MENU_DESKTOP
import dev.nickolaj.pocketnix.managed.CONFIGURE
import dev.nickolaj.pocketnix.managed.MENU_CONFIGURE
import dev.nickolaj.pocketnix.managed.MENU_UPDATES
import dev.nickolaj.pocketnix.managed.SYSTEM
import dev.nickolaj.pocketnix.managed.updateStatus
import dev.nickolaj.pocketnix.workText

/** A row of a host's page. */
internal sealed interface HostRow {
    val label: String

    /** The smaller line under [label]. */
    val detail: String?

    data class Link(
        override val label: String,
        override val detail: String? = null,
        val enabled: Boolean = true,
        /** To a screen of its own; else it does something, or asks about it. */
        val opens: Boolean = true,
        /** What it does can't be taken back. */
        val destroys: Boolean = false,
        val run: () -> Unit = {}
    ) : HostRow

    /** Nothing to tap. */
    data class Fact(override val label: String, override val detail: String) : HostRow

    data class Switch(override val label: String, override val detail: String?, val on: Boolean, val change: (Boolean) -> Unit = {}) : HostRow

    /** One of the settings, whose own words these are. */
    data class Setting(val row: KnobRow<*>) : HostRow {
        override val label get() = row.label
        override val detail get() = row.detail
    }
}

/** Rows under a [title], or under the host's state without one. */
internal data class HostSection(val title: String?, val rows: List<HostRow>)

/** What the page of [guest] goes by. */
internal data class HostFacts(
    val guest: GuestRecord,
    /** What there is to do with it, by the menu's ids: a row that has an entry shows only with it, and greyed when that is. */
    val entries: List<MenuEntry> = emptyList(),
    /** Those of its settings that show. */
    val settings: List<KnobRow<*>> = emptyList(),
    val updates: Updates? = null,
    /** The phone's VM's, as are [jobs]. */
    val checkpoint: Checkpoints.State = Checkpoints.State(),
    val jobs: JobRunner.Standing = JobRunner.Standing(),
    /** What the watch of a machine has to say, if anything. */
    val watch: String? = null,
    val sharesFolders: Boolean = false,
    /** The record a machine that's up is connected by. */
    val connectedBy: GuestRecord.Remote? = null
)

/** What the rows do that have no menu entry. */
internal class HostActions(
    val folders: () -> Unit = {},
    val edit: () -> Unit = {},
    val remove: () -> Unit = {},
    val watch: (Boolean) -> Unit = {},
    val allowJobs: () -> Unit = {}
)

/** The rows of a host's page, under its state. */
internal fun hostSections(f: HostFacts, does: HostActions = HostActions()): List<HostSection> {
    fun entry(id: String, label: String, detail: String? = null, opens: Boolean = true) = f.entries.firstOrNull { it.id == id }?.let { HostRow.Link(label, detail, it.enabled, opens, run = it.run) }
    val folders = HostRow.Link("Shared folders", run = does.folders).takeIf { f.sharesFolders }
    return listOf(
        HostSection(null, listOfNotNull(entry(MENU_CONSOLE, ACTION_CONSOLE), entry(MENU_DESKTOP, "Whole desktop"), entry(MENU_STATUS, "Details"))),
        HostSection(
            "System",
            listOfNotNull(
                entry(MENU_UPDATES, SYSTEM, updatesDetail(f.updates)),
                entry(MENU_CONFIGURE, CONFIGURE),
                entry(MENU_CHECKPOINT, "Checkpoint", checkpointDetail(f.checkpoint)),
                entry(MENU_RESTART_BOOT_MENU, "Restart with boot menu…", opens = false),
                entry(MENU_START_BOOT_MENU, "Start with boot menu", opens = false)
            )
        ),
        when (f.guest) {
            is GuestRecord.Local -> HostSection("This VM", vmRows(f, does, folders))
            is GuestRecord.Remote -> HostSection("This machine", machineRows(f, f.guest, does, folders))
        }
    ).filter { it.rows.isNotEmpty() }
}

private fun vmRows(f: HostFacts, does: HostActions, folders: HostRow?): List<HostRow> {
    val (start, rest) = f.settings.partition { it.knob === KnobRegistry.memoryMb || it.knob === KnobRegistry.startOnBoot }
    val (awake, others) = rest.partition { it.knob === KnobRegistry.wakeLocks }
    return start.map { HostRow.Setting(it) } + listOfNotNull(folders) + awake.map { HostRow.Setting(it) } +
        listOfNotNull(jobsRow(f.jobs, does.allowJobs)) + others.map { HostRow.Setting(it) } + HostRow.Link("Name", run = does.edit)
}

private fun machineRows(f: HostFacts, guest: GuestRecord.Remote, does: HostActions, folders: HostRow?): List<HostRow> {
    val (its, others) = f.settings.partition { it.remoteOnly }
    return listOf(HostRow.Link("Name and address", addressLine(guest, f.connectedBy), run = does.edit)) + its.map { HostRow.Setting(it) } +
        listOfNotNull(HostRow.Switch("Notifications while disconnected", f.watch, guest.watch, does.watch), folders) + others.map { HostRow.Setting(it) } +
        HostRow.Link("Remove…", opens = false, destroys = true, run = does.remove)
}

/** The jobs that the VM is started for, or why it isn't; tapping the reason that Android has asks it to change that. */
private fun jobsRow(jobs: JobRunner.Standing, allow: () -> Unit): HostRow? = when {
    jobs.jobs.isEmpty() -> null
    jobs.lacks == JobRunner.Lack.UNRESTRICTED_BATTERY -> HostRow.Link(JOBS, "Off: needs unrestricted battery use", opens = false, run = allow)
    jobs.lacks == JobRunner.Lack.WAKE_LOCKS -> HostRow.Fact(JOBS, "Off: the VM may not keep the phone awake")
    else -> HostRow.Fact(JOBS, peerText(jobs.jobs.joinToString()))
}

private const val JOBS = "Scheduled jobs"

private fun updatesDetail(u: Updates?): String? = when {
    u == null -> null
    u.busy -> updateStatus(u)
    u.available != null -> "Update ready"
    else -> null
}

internal fun checkpointDetail(state: Checkpoints.State, time: (Long) -> String = ::checkpointTime): String {
    val taken = state.taken
    return state.work?.let(::workText) ?: if (taken != null) "${time(taken.at)}, ${megabytes(taken.allocated)}" else "A copy of the disk to go back to"
}

/** [status] on the host's page, with why its agent refused; why it failed stands under it, with what there is to do. */
internal fun pageStatus(status: GuestStatus): String = when {
    status.phase is VmPhase.Refused -> status.withReason
    status.light == Light.BUSY -> "${status.short}…"
    else -> status.short
}

/** The page's button that starts or connects the host: one that failed has it in [banners] under the reason, unless they ask about its key. */
internal fun pageStart(status: GuestStatus, up: Boolean, canStart: Boolean, banners: List<Banner>): String? = startLabel(status, up, canStart).takeIf { status.phase !is VmPhase.Failed || banners.any { it.id == BANNER_HOST_KEY } }

/** For how long a machine has been connected, from the first minute on; a VM's time is among its details. */
internal fun connectedFor(status: GuestStatus, upMs: Long?): String? {
    val min = (upMs ?: return null) / 60_000
    return when {
        status.boots || status.phase !is VmPhase.Running || min < 1 -> null
        min < 60 -> "$min min"
        else -> "${min / 60} h ${min % 60} min"
    }
}
