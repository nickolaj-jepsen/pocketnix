package dev.nickolaj.pocketnix

import android.util.Log
import dev.nickolaj.pocketnix.agent.AgentException
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.GuestJob
import dev.nickolaj.pocketnix.agent.JobState
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.engine.VmEngine
import dev.nickolaj.pocketnix.host.HostStateSource
import dev.nickolaj.pocketnix.host.HostStateSync
import java.io.IOException
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** How long [JobRunner] waits for what, in ms. */
data class JobWaits(
    /** For a due job whose conditions hold, once Android has started the app for one: a network takes a moment to show. */
    val conditionsMs: Long = 30_000,
    /** For a VM that's just being started or found to be up, or not. */
    val settleMs: Long = 30_000,
    /** For the app's service to be in the foreground. */
    val serviceMs: Long = 10_000,
    /** How long a job's conditions may be gone before it's stopped: a plug that's moved, a network handed over. */
    val toleranceMs: Long = 60_000,
    /** For a job that was told to stop. */
    val stopMs: Long = 120_000,
    /** Past a job's limit, where the agent has stopped it long since. */
    val overrunMs: Long = 180_000,
    /** Before a request that got no answer is sent again. */
    val resendMs: Long = 5_000,
    /** For an update in the guest to finish before the power-off. */
    val updatesMs: Long = 30 * 60_000,
    /** How long no update may have run by then: a rebuild is several, one after the other. */
    val quietMs: Long = 10_000,
    /** For the power-off, whose hard stop comes long before. */
    val powerOffMs: Long = 120_000
)

/** The phone around [JobRunner]. */
class JobWorld(
    val phone: PhoneJobs,
    /** The runner's own, which it starts and stops. */
    val host: HostStateSource,
    val notices: JobNotices,
    val waits: JobWaits = JobWaits(),
    /** The time, in ms since the epoch. */
    val now: () -> Long = System::currentTimeMillis
)

/** What [JobRunner] needs of the app. On the main thread. */
interface JobHost {
    /** The user is looking at the app. */
    val visible: StateFlow<Boolean>

    /** Emits when [tabRuns] may have changed. */
    val tabChanges: Flow<*>

    /** A terminal tab of the active guest runs. */
    val tabRuns: Boolean

    /** Opens the first tab that was held back for an unattended boot. */
    fun openTab()

    /** Why the app mustn't start the local VM now, or null. */
    fun blocked(): String?

    /** Keeps the app's process, and the phone awake, while [JobRunner.hold] is set. False where Android won't. */
    suspend fun keep(): Boolean
}

/**
 * Runs the local guest's jobs ([dev.nickolaj.pocketnix.agent.GuestConfig.jobs]) when Android says it's time, one after the
 * other: in the VM that's up, or in one it boots for them and powers off again, unless the user has come to use that.
 * Works behind an active remote too, on a control stream of its own.
 *
 * How far it got is on disk at each step, so the next process finishes it ([resume]). A job that was begun isn't begun again
 * before its interval is over, whatever became of it, but for the two ends that say so ([JobEnd.again]).
 *
 * Everything runs on [scope]'s dispatcher, the main thread in the app.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class JobRunner(
    private val active: ActiveGuest,
    private val world: JobWorld,
    private val app: JobHost,
    private val appVersion: String,
    private val scope: CoroutineScope
) {
    private val waits = world.waits
    private val settings get() = active.forLocal

    private val _hold = MutableStateFlow<String?>(null)

    /** What the app's process and the phone's wakefulness are needed for, e.g. `job backup`: from before the boot until the VM is down, or the user's. */
    val hold: StateFlow<String?> = _hold.asStateFlow()

    private val _asking = MutableStateFlow<List<String>>(emptyList())

    /** The jobs that only wait for the user to allow the app its battery use, if they haven't said no to them. */
    val asking: StateFlow<List<String>> = _asking.asStateFlow()

    /** The jobs the guest declares, by name, and what keeps the phone from starting the VM for them; null for nothing. */
    data class Standing(val jobs: List<String> = emptyList(), val lacks: Lack? = null)

    enum class Lack { UNRESTRICTED_BATTERY, WAKE_LOCKS }

    private val _standing = MutableStateFlow(Standing())

    /** What the VM's page says of the jobs, also of those the user said no to. */
    val standing: StateFlow<Standing> = _standing.asStateFlow()

    /** Something is under way, from [fire] or [resume] until nothing is left of it. */
    private var busy = false

    /** An Android job of ours still runs, which a new plan would end. */
    private var inHand = false

    private var session: Session? = null
    private var running: String? = null

    /** A job booted the VM that's up, and nobody has used it. */
    val unattended: Boolean get() = session?.unattended() == true

    /** The user wants the local VM, so it stays up. */
    fun claim() {
        session?.claim()
    }

    /** A switch can take the tabs away before their change reaches the collector. */
    internal fun leavingLocal() {
        if (app.visible.value || app.tabRuns) session?.claim(openTab = false)
    }

    /** The local guest's config declares [jobs]. */
    fun declared(jobs: List<GuestJob>) {
        if (jobs == settings.guestJobs) return
        settings.guestJobs = jobs
        schedule()
    }

    /** The user won't have the phone start the VM for the jobs there are now. */
    fun decline() {
        settings.jobsDeclined = settings.guestJobs.mapTo(LinkedHashSet()) { it.name }
        look()
    }

    /** Android tells of none of it: the user may have allowed the app its battery use or taken that back, and a force-stop unschedules everything. */
    fun repair() {
        look()
        if (busy) return
        guard("scheduling") {
            val plan = planned()
            if (plan.mapTo(HashSet()) { it.id } != world.phone.scheduled()) world.phone.schedule(plan)
        }
    }

    private fun look() {
        val jobs = settings.guestJobs.map { it.name }
        val lacks = if (!mayStayAwake()) {
            Lack.WAKE_LOCKS
        } else if (!allowed()) {
            Lack.UNRESTRICTED_BATTERY
        } else {
            null
        }
        _standing.value = Standing(jobs, lacks)
        _asking.value = jobs.takeIf { lacks == Lack.UNRESTRICTED_BATTERY && !settings.jobsDeclined.containsAll(it) }.orEmpty()
    }

    private fun allowed() = guard("the battery exemption", false) { world.phone.allowed }

    // A phone that may sleep in the middle would leave the VM up for hours.
    private fun mayStayAwake() = settings[KnobRegistry.wakeLocks]

    private fun planned(): List<PhoneJob> = if (allowed() && mayStayAwake()) plan(settings.guestJobs, records(), world.now()) else emptyList()

    private fun schedule() {
        look()
        if (inHand) return
        val stored = settings.jobRecords
        val settled = stored.settled(world.now())
        if (settled != stored) settings.keepJobRecords(settled)
        guard("scheduling") { world.phone.schedule(planned()) }
    }

    private fun records(): Map<String, JobRecord> = settings.jobRecords.settled(world.now())

    private fun due(): List<GuestJob> {
        val records = records()
        val now = world.now()
        return settings.guestJobs.filter { dueAt(it, records[it.name], now) <= now }.sortedBy { dueAt(it, records[it.name], now) }
    }

    private fun fits(job: GuestJob) = world.host.state.value?.let(job::holds) == true

    /** The dump's line. */
    fun line(): String {
        val records = records()
        val now = world.now()
        val next = settings.guestJobs.joinToString(",") { "${it.name}@${Instant.ofEpochMilli(dueAt(it, records[it.name], now)).truncatedTo(ChronoUnit.SECONDS)}" }
        return "jobs allowed=${allowed()} running=${running ?: "none"} next=${next.ifEmpty { "none" }}"
    }

    /** Android started the app for the jobs of [PhoneJob] [id]. [handedOver] is called once, when its wake lock is no longer needed. */
    fun fire(id: Int, handedOver: () -> Unit) {
        // What's due is run or scheduled anew by what's under way.
        if (busy) return guard("ending an Android job") { handedOver() }
        inHand = true
        work {
            val begun = try {
                begin(id)
            } finally {
                inHand = false
                guard("ending an Android job") { handedOver() }
            }
            if (begun != null) {
                schedule()
                begun.session.runAll(begun.run)
            }
        }
    }

    /** Finishes what the last process left: the job goes on in a VM that outlived it, and is told to be cut off otherwise. */
    fun resume() {
        val left = settings.jobRecords.filterValues { it.run != null }
        val (name, record) = left.entries.firstOrNull { it.value.run?.ended == false } ?: left.entries.firstOrNull() ?: return repair()
        val last = record.run ?: return
        val engine = active.local
        if (!engine.state.value.up()) {
            clearRuns()
            if (!last.ended) tell(name, JobEnd.CutOff)
            return repair()
        }
        val job = settings.guestJobs.firstOrNull { it.name == name }
        val run = job?.takeIf { !last.ended }?.let { Run(it, last.ref, record.copy(run = null), last.reboots) }
        // Both at once: the VM's link may be up any moment, and gives a guest that's the user's its first tab.
        val session = Session(engine, active.localBoots.value, ours = last.powerOff)
        hold(name)
        work {
            // Refused, the VM is all the more to be seen to its end.
            app.keep()
            session.runAll(run)
        }
    }

    /** Runs [block] as the one thing under way, and leaves nothing of it behind, whatever it throws. */
    private fun work(block: suspend () -> Unit) {
        busy = true
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.e(TAG, "the jobs", e)
            } finally {
                session = null
                running = null
                guard("the phone's state") { world.host.stop() }
                // All in one turn: an Android job that this starts finds nothing under way.
                guard("the plan") { schedule() }
                busy = false
                _hold.value = null
            }
        }
    }

    private fun hold(job: String) {
        running = job
        _hold.value = "job $job"
    }

    private class Begun(val session: Session, val run: Run)

    /** One run of [job]. */
    private class Run(
        @Volatile var job: GuestJob,
        val ref: String,
        /** The job's record without this run. */
        val before: JobRecord?,
        /** [JobRecord.Run.reboots]. */
        var reboots: Int = JobRecord.Run.UNASKED
    ) {
        val asked get() = reboots != JobRecord.Run.UNASKED
    }

    /** Goes as far as the VM that's booting or up, with the first run in its records, or null when nothing can run now. */
    private suspend fun begin(id: Int): Begun? {
        if (!allowed() || !mayStayAwake()) return null
        world.host.start()
        withTimeoutOrNull(waits.conditionsMs) { world.host.state.first { next() != null } }
        // What Android takes to hold may never look so here, like a network without a way out.
        val first = next() ?: return putOff(id)
        hold(first.name)
        if (!app.keep()) return putOff(id)
        withTimeoutOrNull(waits.settleMs) { active.local.state.first { it != VmState.Starting } }

        // All in one turn, as a start, a stop or a checkpoint may come at any other time.
        val job = next() ?: return putOff(id)
        val engine = active.local
        val up = engine.state.value.up()
        val why = app.blocked() ?: "the VM is going down".takeIf { active.localGoingDown() } ?: "the VM is still starting".takeIf { engine.state.value == VmState.Starting }
        if (why != null) {
            Log.i(TAG, "not now: $why")
            return putOff(id)
        }
        hold(job.name)
        // Before the boot: a job that takes the app down with it mustn't come right back.
        val run = record(job, powerOff = !up) ?: return putOff(id)
        if (!up && !active.startLocal()) {
            finish(run, JobEnd.NotStarted("The VM couldn't be started."), powerOff = false)
            return null
        }
        return Begun(Session(active.local, active.localBoots.value, ours = !up), run)
    }

    /** The job that's due longest of those whose conditions hold and that aren't among [done]. */
    private fun next(done: Set<String> = emptySet()): GuestJob? = due().firstOrNull { it.name !in done && fits(it) }

    /** Has the jobs that can't run now, though Android started the app for them ([id]) or nothing else keeps them from it, wait a while. */
    private fun putOff(id: Int? = null): Begun? {
        val now = world.now()
        val put = due().filter { it.phoneJob == id || fits(it) }.associate { it.name to JobRecord(now, (records()[it.name]?.tries ?: 0) + 1) }
        if (put.isNotEmpty()) settings.keepJobRecords(records() + put)
        return null
    }

    /** Begins a run of [job] in the records, and is over any other; null when they wouldn't outlast a crash. */
    private fun record(job: GuestJob, powerOff: Boolean): Run? {
        val old = records()
        val run = Run(job, UUID.randomUUID().toString(), old[job.name]?.copy(run = null))
        val begun = JobRecord(world.now(), run = JobRecord.Run(run.ref, run.reboots, powerOff))
        if (settings.keepJobRecords(old.withoutRuns() + (job.name to begun))) return run
        Log.w(TAG, "the phone can't keep the record of a run")
        settings.keepJobRecords(old)
        return null
    }

    private fun changeRun(change: (JobRecord.Run) -> JobRecord.Run?) {
        val old = settings.jobRecords
        val new = old.mapValues { (_, r) -> r.copy(run = r.run?.let(change)) }
        if (new != old) settings.keepJobRecords(new)
    }

    private fun clearRuns() = changeRun { null }

    /** Records and tells [run]'s [end]. With [powerOff], the record still says that the VM is to go off. */
    private fun finish(run: Run, end: JobEnd, powerOff: Boolean) {
        val now = world.now()
        val after = when {
            end == JobEnd.Gone -> run.before ?: JobRecord(now)
            end.again -> JobRecord(now, (run.before?.tries ?: 0) + 1)
            else -> JobRecord(now)
        }
        val left = JobRecord.Run(run.ref, run.reboots, powerOff = true, ended = true).takeIf { powerOff }
        settings.keepJobRecords(records().withoutRuns() + (run.job.name to after.copy(run = left)))
        Log.i(TAG, "job ${run.job.name}: ${end.javaClass.simpleName}")
        if (end != JobEnd.Gone) tell(run.job.name, end)
    }

    private fun tell(job: String, end: JobEnd) = guard("telling of a job") { world.notices.tell(job, end) }

    /** The VM the jobs run in, and the stream to its agent. [ours]: a job booted it. */
    private inner class Session(private val engine: VmEngine, private val boot: Int, ours: Boolean) {
        // Its end drops what's still followed.
        private val parts = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
        private val channel = ControlChannel(parts, appVersion, features = SERVED)
        private val claimed = MutableStateFlow(!ours)

        /** The agent is past answering, so there's no more to ask of it. */
        private var silent = false

        init {
            session = this
        }

        private fun sameVm() = active.localBoots.value == boot && engine.state.value.up()

        private fun used() = active.guest.value is GuestRecord.Local && (app.visible.value || app.tabRuns)

        fun unattended() = !claimed.value && sameVm() && !used()

        fun claim(openTab: Boolean = true) {
            if (claimed.value || !sameVm()) return
            claimed.value = true
            changeRun { it.copy(powerOff = false).takeIf { run -> !run.ended } }
            if (openTab && active.guest.value is GuestRecord.Local && !active.localGoingDown()) guard("the first tab") { app.openTab() }
        }

        /** [unattended], for as long as it's followed. */
        private val left: Flow<Boolean> = combine(listOf(engine.state, active.localBoots, claimed, app.visible, active.guest, app.tabChanges)) { unattended() }.distinctUntilChanged()

        /** Runs [first], then every other job that's due and may run, and leaves the VM off if it was booted for them. */
        suspend fun runAll(first: Run?) {
            try {
                try {
                    open()
                    runEach(first)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    // Whatever it was, it's no reason to leave the VM on.
                    Log.e(TAG, "the jobs", e)
                    silent = true
                }
                // Android starts the app at once for what's still due, which would bring back a VM that was just stopped.
                guard("putting off the rest") { if (!usable()) putOff() }
                powerOff()
            } finally {
                channel.stop()
                parts.cancel()
                clearRuns()
            }
        }

        private suspend fun runEach(first: Run?) {
            val done = HashSet<String>()
            var run = first
            while (run != null) {
                hold(run.job.name)
                done += run.job.name
                finish(run, outcome(run), powerOff = unattended())
                run = if (usable()) next(done)?.let { record(it, powerOff = unattended()) } else null
            }
        }

        /** Another job may run here: a guest past answering has no use for one, and one that's going down none to give. */
        private fun usable() = !silent && sameVm() && !active.localGoingDown() && !active.diskHeld.value

        private fun open() {
            world.host.start()
            parts.launch { engine.state.collect { channel.follow(it, engine.dialer, boots = true) } }
            parts.launch { channel.config.filterNotNull().collect { declared(it.jobs) } }
            // The phone's state belongs to the stream that sent it last, and with a local guest active that's the app's own.
            parts.launch {
                active.guest.map { it is GuestRecord.Remote }.distinctUntilChanged().collectLatest { behind -> if (behind) HostStateSync(channel, world.host.state).run() }
            }
            parts.launch { combine(app.visible, active.guest, app.tabChanges) { _, _, _ -> }.collect { if (used()) claim() } }
        }

        /** Has the agent run [run], and waits for its end, which always comes: each part here that waits gives up at some point. */
        private suspend fun outcome(run: Run): JobEnd = coroutineScope {
            val end = CompletableDeferred<JobEnd>()
            val accepted = CompletableDeferred<Unit>()
            val stop = CompletableDeferred<Unit>()
            // At once: the events have no replay.
            val watching = launch(start = CoroutineStart.UNDISPATCHED) {
                launch(start = CoroutineStart.UNDISPATCHED) {
                    channel.events.collect { ev ->
                        val state = JobState.parse(ev)?.takeIf { it.ref == run.ref } ?: return@collect
                        accepted.complete(Unit)
                        if (state.ended) end.complete(told(run, state, stop.isCompleted))
                    }
                }
                launch { end.complete(vmEnds(run)) }
                launch { channel.link.collectLatest { link -> if (!stop.isCompleted) ask(run, link, accepted)?.let(end::complete) } }
                launch {
                    if (withTimeoutOrNull(REACH_LATES * engine.agentLateMs) { accepted.await() } == null) {
                        silent = true
                        end.complete(if (run.asked) JobEnd.CutOff else JobEnd.NotStarted("The VM didn't answer."))
                    } else {
                        delay(run.job.limitMs + waits.overrunMs)
                        silent = true
                        end.complete(JobEnd.Overrun(emptyList()))
                    }
                }
                launch {
                    world.host.state.map { fits(run.job) }.distinctUntilChanged().collectLatest { holds ->
                        if (!holds) {
                            delay(waits.toleranceMs)
                            stop.complete(Unit)
                        }
                    }
                }
                launch {
                    stop.await()
                    if (run.asked) {
                        withTimeoutOrNull(waits.stopMs) { askToStop(run) }
                        silent = true
                    }
                    end.complete(JobEnd.Interrupted(run.job))
                }
            }
            end.await().also { watching.cancel() }
        }

        /** Waits for the VM that [run] is in to go. */
        private suspend fun vmEnds(run: Run): JobEnd {
            var ran = false
            combine(engine.state, active.localBoots) { s, _ -> s }.first { s ->
                if (s == VmState.Running) ran = true
                // Up but not running, the guest reboots, and a job that does that would do so again.
                !sameVm() || (run.asked && ran && s != VmState.Running)
            }
            val failure = engine.state.value as? VmState.Failed
            return if (failure != null && !run.asked) JobEnd.NotStarted(failure.message) else JobEnd.CutOff
        }

        /** Sends [run] over a [link] that came up, each time, as that's how its state comes back after a loss; the run's end, if that's plain by now. */
        private suspend fun ask(run: Run, link: ControlChannel.Link, accepted: CompletableDeferred<Unit>): JobEnd? {
            // Then the unit may have run, whatever the agent of now knows of it.
            val before = run.asked
            if (link is ControlChannel.Link.Refused) return if (before) JobEnd.CutOff else JobEnd.NotStarted("The VM refused pocketnix: ${link.reason}")
            if (link !is ControlChannel.Link.Up) return null
            if (before) {
                // It rebooted with nobody looking.
                if (engine.guestReboots != run.reboots) return JobEnd.CutOff
            } else {
                val jobs = channel.config.filterNotNull().first().jobs
                // [open]'s collector may get its turn only after the next run is chosen, which goes by these.
                declared(jobs)
                run.job = jobs.firstOrNull { it.name == run.job.name } ?: return JobEnd.Gone
                world.host.state.first { fits(run.job) }
                run.reboots = engine.guestReboots
                changeRun { if (it.ref == run.ref) it.copy(reboots = run.reboots) else it }
            }
            return try {
                insist(JSONObject().put("type", Wire.TYPE_JOB_RUN).put("job", run.job.name).put("ref", run.ref))
                accepted.complete(Unit)
                null
            } catch (e: AgentException) {
                if (before || accepted.isCompleted) JobEnd.CutOff else JobEnd.NotStarted(e.message ?: "The VM refused it.")
            }
        }

        /** Asks for the end of [run], whose state tells when that is. Never returns by itself. */
        private suspend fun askToStop(run: Run): Nothing {
            channel.link.collectLatest { link ->
                if (link !is ControlChannel.Link.Up) return@collectLatest
                try {
                    insist(JSONObject().put("type", Wire.TYPE_JOB_STOP).put("ref", run.ref))
                } catch (e: AgentException) {
                    Log.w(TAG, "job ${run.job.name} can't be stopped: ${e.message}")
                }
            }
            awaitCancellation()
        }

        /** Sends [request] until the agent has answered; the caller's end is this one's. */
        private suspend fun insist(request: JSONObject) {
            while (true) {
                try {
                    channel.call(request)
                    return
                } catch (e: AgentException) {
                    throw e
                } catch (e: IOException) {
                    Log.i(TAG, "${e.message}")
                }
                delay(waits.resendMs)
            }
        }

        /** What [state], the last of [run], comes to. */
        private fun told(run: Run, state: JobState, stopped: Boolean): JobEnd = when (state.phase) {
            Wire.JOB_DONE -> JobEnd.Done

            Wire.JOB_OVERRUN -> JobEnd.Overrun(state.log)

            // Units end with the VM, and with what the phone stops having, which some are bound to.
            else -> when {
                active.localGoingDown() || active.diskHeld.value -> JobEnd.CutOff
                stopped || !fits(run.job) -> JobEnd.Interrupted(run.job)
                state.phase == Wire.JOB_STOPPED -> JobEnd.CutOff
                else -> JobEnd.Failed(state.log)
            }
        }

        /** Powers off the VM if it's [unattended], and returns once it's down. */
        private suspend fun powerOff() {
            if (!unattended()) return
            // A guest that rebooted, or lost the link a moment ago, is best asked. The rest is the hard stop's.
            if (!silent) withTimeoutOrNull(engine.agentLateMs) { combine(channel.link, left) { link, left -> link != ControlChannel.Link.Down || !left }.first { it } }
            if (withTimeoutOrNull(waits.updatesMs) { updatesOver() } == null) Log.w(TAG, "the guest still updates; powering it off all the same")
            if (!unattended()) return
            // Not cancelled by the wait's end, which would turn a poweroff under way into a hard stop.
            val stop = scope.launch { active.stopLocal { channel.request(Wire.TYPE_POWEROFF) } }
            if (withTimeoutOrNull(waits.powerOffMs) { stop.join() } == null) Log.w(TAG, "the VM doesn't go down")
        }

        /** Waits until no update has run in the guest for a while, or the VM is no longer ours to stop. */
        private suspend fun updatesOver() {
            combine(channel.updates.map { it?.busy == true }, left) { busy, left -> Pair(busy && left, left) }
                .distinctUntilChanged()
                .mapLatest { (busy, left) ->
                    if (busy) awaitCancellation()
                    if (left) delay(waits.quietMs)
                }
                .first()
        }
    }

    private companion object {
        const val TAG = "JobRunner"

        /** How many times [VmEngine.agentLateMs] the agent has to take a job. */
        const val REACH_LATES = 2

        /** Not all the app does: the agent would have this stream answer a question, which nobody is there for. */
        val SERVED: Map<String, Int> = mapOf(
            Wire.FEATURE_CONTROL to Wire.FEATURE_CONTROL_VERSION,
            Wire.FEATURE_HOST to Wire.FEATURE_HOST_VERSION,
            Wire.FEATURE_JOBS to Wire.FEATURE_JOBS_VERSION
        )
    }
}

/** These records, with no run under way. */
private fun Map<String, JobRecord>.withoutRuns() = mapValues { (_, r) -> if (r.run == null) r else r.copy(run = null) }
