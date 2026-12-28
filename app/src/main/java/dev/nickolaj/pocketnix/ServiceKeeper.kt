package dev.nickolaj.pocketnix

import android.app.Service
import android.util.Log
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.WakeHolder
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.service.NoticeHost
import dev.nickolaj.pocketnix.service.VmHostService
import dev.nickolaj.pocketnix.service.VmNotice
import dev.nickolaj.pocketnix.service.VmService
import dev.nickolaj.pocketnix.service.hostNotice
import dev.nickolaj.pocketnix.service.vmNotice
import dev.nickolaj.pocketnix.service.wakeHoldersOf
import dev.nickolaj.pocketnix.service.wakeText
import dev.nickolaj.pocketnix.service.withJob
import dev.nickolaj.pocketnix.ui.watchedLine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Keeps [VmService] and [VmHostService] running while anything needs them, and
 * owns the foreground notification state and wake-lock holder flows.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal class ServiceKeeper(
    scope: CoroutineScope,
    private val active: ActiveGuest,
    /** Every guest's that has a session, by id. */
    private val statuses: StateFlow<Map<String, GuestStatus>>,
    control: StateFlow<ControlChannel>,
    settings: Settings,
    private val checkpoints: Checkpoints,
    private val watches: Watches,
    private val jobs: JobRunner,
    engines: AppEngines,
    private val startKeeper: (Class<out Service>) -> Unit
) {
    /** Android refused the service of the local VM's own process, so only this one keeps that. */
    private val hostRefused = MutableStateFlow(false)

    /** The local VM has no need of this process, or of its service. */
    private val localKeepsItself: StateFlow<Boolean> =
        combine(active.localOwnProcess, hostRefused) { own, refused -> own && !refused }.stateIn(scope, SharingStarted.Eagerly, active.localOwnProcess.value)

    private val _serviceRefused = MutableStateFlow(false)

    /** A guest runs without its foreground service, so Android may kill a VM with the app at any time. */
    val serviceRefused: StateFlow<Boolean> = _serviceRefused.asStateFlow()

    /** [VmService] has said that it runs since the last [startService]. */
    private val serviceRuns = MutableStateFlow(false)

    /** Android showed the app's notifications as it was last in front; false until then, as a service may have started with them off. */
    private var notified = false

    /** What the foreground notification says, which [VmService] follows. Off is never true while [mainKeeps] is. */
    val notice: StateFlow<VmNotice> =
        combine(
            combine(active.guest, statuses, active.localState, active.guests, localKeepsItself) { _, _, _, _, _ -> },
            combine(active.diskHeld, checkpoints.state, combine(watches.running, watches.states, watches.due, ::Triple), jobs.hold, active.upGuests) { _, _, _, _, _ -> }
        ) { _, _ -> noticeNow() }
            .stateIn(scope, SharingStarted.Eagerly, noticeNow())

    private val guestHolders: StateFlow<List<WakeHolder>?> =
        combine(
            control.flatMapLatest { it.wake },
            control.flatMapLatest { it.link },
            active.state,
            settings.flow(KnobRegistry.wakeLocks)
        ) { wake, link, s, allowed ->
            wakeHoldersOf(wake, link is ControlChannel.Link.Up, s == VmState.Running, allowed)
        }.stateIn(scope, SharingStarted.Eagerly, null)

    /** [JobRunner.hold] as a reason to stay awake, which the local guest's own setting decides, whichever guest is active. */
    private val jobHolder: Flow<String?> = combine(jobs.hold, active.forLocal.flow(KnobRegistry.wakeLocks)) { job, allowed -> job.takeIf { allowed } }

    /** Who the phone stays awake for (see [wakeHoldersOf] and [withJob]), or null. */
    val wakeHolders: StateFlow<List<WakeHolder>?> =
        combine(guestHolders, jobHolder, ::withJob).stateIn(scope, SharingStarted.Eagerly, null)

    /** [wakeHolders] that this process keeps the phone awake for: not those of a local VM that keeps itself, but for a job, whose VM may yet have to boot. */
    val wakeHoldersHere: StateFlow<List<WakeHolder>?> =
        combine(guestHolders, active.guest, localKeepsItself, jobHolder) { holders, guest, itself, job -> withJob(holders.takeUnless { itself && guest is GuestRecord.Local }, job) }
            .stateIn(scope, SharingStarted.Eagerly, null)

    init {
        scope.launch {
            combine(active.localOwnProcess, active.guests, active.guest, statuses, wakeHolders) { own, guests, guest, statuses, holders ->
                if (own) hostNotice(guests.first(), statuses.getValue(GuestRecord.LOCAL_ID), holders?.takeIf { guest is GuestRecord.Local }?.let(::wakeText)) else null
            }.filterNotNull().distinctUntilChanged().collect(engines::tellHosts)
        }
        scope.launch {
            watches.running.map { it.isNotEmpty() }.distinctUntilChanged().collectLatest { any ->
                if (!any) return@collectLatest
                // The service ends at a notice that's off, so not before this one's word of the watch.
                notice.first { !it.off }
                startService()
            }
        }
    }

    private fun noticeNow(): VmNotice {
        val front = active.guest.value.id
        val up = active.upGuests.value
        val here = active.guests.value.filter { if (it is GuestRecord.Local) active.localState.value.up() && !localKeepsItself.value else it.id in up || (it.id == front && active.state.value.up()) }
        fun status(g: GuestRecord) = statuses.value[g.id] ?: GuestStatus(VmPhase.Stopped, boots = g is GuestRecord.Local)
        // One that only rests until its watch is no less watched. As one state follows another, a machine can be in two of them.
        val watched = (watches.running.value + watches.due.value).distinctBy { it.id }.filter { w -> here.none { it.id == w.id } }
        val notice = vmNotice(
            here.map { NoticeHost(it.id, it.name, status(it)) },
            front,
            vmName = active.guests.value.first().name,
            watched = watched.map { NoticeHost(it.id, it.name, status(it), watchedLine(status(it), watches.states.value[it.id], sessions = null)) },
            work = diskWork(),
            job = jobs.hold.value
        )
        // What's up is told a moment late: a VM just started again must keep the service that kept its disk's work.
        return if (notice.off && mainKeeps()) notice.copy(off = false) else notice
    }

    /** What the notice says the app does on the local VM's disk, while it holds that. */
    private fun diskWork(): String? = if (active.diskHeld.value) checkpoints.state.value.work?.let(::workText) ?: "Working on the VM's disk…" else null

    /**
     * Something needs this process and so [VmService]: any connected remote, a watched machine, a local VM that lives in it
     * or that has only this process to keep its own, work on the disk of one that's off, or a job, which sees to the VM's end.
     */
    private fun mainKeeps(): Boolean {
        val local = active.local
        val anyRemoteUp = (active.upGuests.value - GuestRecord.LOCAL_ID).isNotEmpty() || active.engine.value.let { it !== local && it.state.value.up() }
        return anyRemoteUp || (local.state.value.up() && (!local.ownProcess || hostRefused.value)) || active.diskHeld.value || watches.running.value.isNotEmpty() || watches.due.value.isNotEmpty() || jobs.hold.value != null
    }

    /** [JobHost.keep]: a service that [waitMs] hears nothing of counts as refused. */
    suspend fun keepForJob(waitMs: Long): Boolean = withTimeoutOrNull(waitMs) {
        // The service ends at a notice that's off.
        notice.first { !it.off }
        if (!startServices()) return@withTimeoutOrNull false
        serviceRuns.first { it }
    } ?: false

    /** (Re)starts the foreground services that keep what needs them, if anything does; Android refuses them from the background. */
    fun startService() {
        startServices()
    }

    /** [startService]; false when [VmService] was needed and refused. */
    private fun startServices(): Boolean {
        serviceRuns.value = false
        val hosted = active.local.let { it.ownProcess && it.state.value.up() }
        hostRefused.value = hosted && !started(VmHostService::class.java)
        val mainRefused = mainKeeps() && !started(VmService::class.java)
        _serviceRefused.value = hostRefused.value || mainRefused
        return !mainRefused
    }

    private fun started(service: Class<out Service>): Boolean = runCatching { startKeeper(service) }
        .onFailure { Log.w(TAG, "${service.simpleName} refused: ${it.message}") }
        .isSuccess

    /**
     * The app is in front, where Android refuses no service: one it refused starts now. So does one whose notification
     * Android dropped, as it shows the app's again now that it [notifies].
     */
    fun retryService(notifies: Boolean) {
        // Whether a VM found running has its service, nothing here can tell; to start it again changes nothing.
        if (serviceRefused.value || active.localOwnProcess.value || (notifies && !notified)) startService()
        notified = notifies
    }

    /** [VmService] reports that it runs in the foreground. */
    fun serviceStarted() {
        serviceRuns.value = true
        _serviceRefused.value = hostRefused.value
    }

    private companion object {
        const val TAG = "ServiceKeeper"
    }
}
