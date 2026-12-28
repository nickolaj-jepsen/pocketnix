package dev.nickolaj.pocketnix

import android.app.Activity
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.FakeAgent
import dev.nickolaj.pocketnix.agent.FakeConn
import dev.nickolaj.pocketnix.agent.Frames
import dev.nickolaj.pocketnix.agent.GuestJob
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.AppForeground
import dev.nickolaj.pocketnix.core.FakeContext
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.engine.VmEngine
import dev.nickolaj.pocketnix.engine.VmSettings
import dev.nickolaj.pocketnix.service.VmHostService
import dev.nickolaj.pocketnix.service.VmService
import dev.nickolaj.pocketnix.terminal.Tab
import dev.nickolaj.pocketnix.terminal.TerminalFeature
import dev.nickolaj.pocketnix.vmproc.HostedEngine
import dev.nickolaj.pocketnix.vmproc.HostedVm
import dev.nickolaj.pocketnix.vmproc.parcel
import java.io.Closeable
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val HOUR = 3_600_000L

private val backup = GuestJob("backup", charging = true, unmetered = true, intervalMs = 24 * HOUR, limitMs = HOUR)
private val sync = GuestJob("sync", charging = false, unmetered = false, intervalMs = 6 * HOUR, limitMs = HOUR)

/** The agent of a guest that declares [jobs]: it says how a run goes only when the test does. */
private class JobAgent(vararg declared: GuestJob) : Closeable {
    @Volatile var jobs = declared.toList()

    class Asked(val conn: FakeConn, val msg: JSONObject) {
        val type: String get() = msg.optString("type")
        val ref: String get() = msg.optString("ref")
    }

    /** What the runner's stream asked, in order; the app's own has the app's features. */
    val asked = CopyOnWriteArrayList<Asked>()
    val hellos = CopyOnWriteArrayList<JSONObject>()
    private val streams = CopyOnWriteArrayList<FakeConn>()

    /** The guest shuts down. */
    @Volatile var onPoweroff: () -> Unit = {}

    /** An error's code for each job-run, in place of taking it. */
    @Volatile var refusal: String? = null

    /** The answer to job-run is lost. */
    @Volatile var mute = false

    /** The state of updates it sends as a stream connects. */
    @Volatile var updates: String? = null

    /** Before a control stream's Hello is answered, with whether it's the runner's. */
    @Volatile var onHello: (runners: Boolean) -> Unit = {}

    private val agent = FakeAgent(answer = { hello ->
        if (hello.optString("stream") == Wire.STREAM_CONTROL) onHello(hello.runners())
        emptyMap()
    }) { c ->
        when (c.hello.optString("stream")) {
            Wire.STREAM_CONTROL -> control(c)

            // Until its tab ends.
            Wire.STREAM_PTY -> while (Frames.read(c.input) != null) Unit
        }
    }
    val dialer get() = agent.dialer
    val port get() = agent.port

    private fun control(c: FakeConn) {
        hellos += c.hello
        c.send(JSONObject().put("type", Wire.TYPE_CONFIG).put("hostname", "phone").put("jobs", JSONArray(jobs.map { it.json() })))
        updates?.let { c.send(JSONObject().put("type", Wire.TYPE_UPDATES).put("state", it)) }
        streams += c
        while (true) {
            val req = c.readJson() ?: break
            val type = req.optString("type")
            if (c.hello.runners()) asked += Asked(c, req)
            val error = refusal
            if (type == Wire.TYPE_JOB_RUN && mute) continue
            if (type == Wire.TYPE_JOB_RUN && error != null) {
                c.sendError("no", error, req.optInt("id"))
            } else {
                c.send(JSONObject().put("type", type).put("id", req.optInt("id")))
            }
            if (type == Wire.TYPE_POWEROFF) onPoweroff()
        }
        streams -= c
    }

    private fun JSONObject.runners() = !getJSONObject("features").has(Wire.FEATURE_NOTIFY)

    fun of(type: String) = asked.filter { it.type == type }

    val runs get() = of(Wire.TYPE_JOB_RUN)

    fun push(msg: JSONObject) = streams.forEach { c -> runCatching { c.send(msg) } }

    /** Run [ref] is in [phase], as every stream hears. */
    fun state(ref: String, phase: String, vararg log: String, job: String = "backup") = push(JSONObject().put("type", Wire.TYPE_JOB_STATE).put("job", job).put("ref", ref).put("phase", phase).put("log", JSONArray(log.toList())))

    override fun close() = agent.close()
}

class JobRunnerTest {
    private val files = Files.createTempDirectory("job-runner").toFile()
    private val agent = JobAgent(backup)
    private val desk = RigAgent()
    private val phone = FakeJobPhone()
    private val rigs = ArrayList<VmRig>()
    private var boots = 0

    /** Android got its job back. */
    private val handedOver = CompletableDeferred<Unit>()

    private fun rig(
        agent: JobAgent = this.agent,
        lateMs: Long = VmEngine.AGENT_LATE_MS,
        avf: HostedVm? = null,
        heldBy: () -> String? = { null },
        phone: FakeJobPhone = this.phone,
        immediate: Boolean = false,
        prepare: (FakeContext) -> Unit = {}
    ) = VmRig(files, agent.dialer, localLateMs = lateMs, immediate = immediate, hosted = listOfNotNull(avf?.hosted), diskHeldElsewhere = heldBy, jobs = phone, prepare = prepare).also { rig ->
        rigs += rig
        val onStart = rig.local.onStart
        rig.local.onStart = {
            boots++
            onStart()
        }
        agent.onPoweroff = { (avf?.engine?.state ?: rig.local.state).value = VmState.Stopped }
        rig.onMain { if (rig.vm.active.forLocal.guestJobs.isEmpty()) rig.vm.jobs.declared(agent.jobs) }
    }

    @After
    fun tearDown() {
        rigs.forEach { it.close() }
        agent.close()
        desk.close()
        files.deleteRecursively()
    }

    private fun VmRig.fire(id: Int = 3) = onMain { vm.jobs.fire(id) { handedOver.complete(Unit) } }

    private fun VmRig.record(job: String = "backup") = vm.active.forLocal.jobRecords[job]

    private fun VmRig.up() = local.state.value.up()

    private fun VmRig.awaitRun(n: Int = 1, of: JobAgent = agent): JobAgent.Asked {
        await("run $n of a job") { of.runs.size >= n }
        return of.runs[n - 1]
    }

    private fun VmRig.awaitIdle() = await("the jobs' end") { vm.jobs.hold.value == null }

    private fun VmRig.tabs() = vm.features.feature(TerminalFeature::class)!!.tabs.all().filter { it.kind is Tab.Kind.Pty }

    private fun VmRig.toDesk() {
        onMain { vm.tcpExtra("127.0.0.1:${desk.port}") }
        await("the remote") { vm.control.link.value is ControlChannel.Link.Up && vm.active.guest.value is GuestRecord.Remote }
    }

    private fun ends() = phone.told.toList()

    @Test
    fun bootsRunsAndPowersOff() {
        val rig = rig()
        rig.fire()
        val run = rig.awaitRun()
        assertTrue("Android has its job back, as the service keeps the app", handedOver.isCompleted)
        assertTrue(VmService::class.java in rig.keepers)
        assertEquals("backup", run.msg.getString("job"))
        assertEquals("job backup", rig.vm.jobs.hold.value)
        assertEquals(run.ref, rig.record()?.run?.ref)
        assertEquals("no shell nobody asked for", emptyList<Tab>(), rig.tabs())

        agent.state(run.ref, Wire.JOB_RUNNING)
        agent.state(run.ref, Wire.JOB_DONE)
        rig.awaitIdle()
        assertFalse(rig.up())
        assertEquals("asked, not stopped hard", listOf(Wire.TYPE_POWEROFF), agent.asked.map { it.type }.drop(1))
        assertEquals(0, rig.local.forceStops)
        assertEquals(listOf("backup" to JobEnd.Done), ends())
        assertEquals(JobRecord(phone.now), rig.record())
        assertEquals("a day from now", listOf(PhoneJob(3, charging = true, unmetered = true, delayMs = 24 * HOUR)), phone.plans.last())
    }

    @Test
    fun whatTheGuestSaysOfAFailureIsTold() {
        val rig = rig()
        rig.fire()
        agent.state(rig.awaitRun().ref, Wire.JOB_FAILED, "no space left")
        rig.awaitIdle()
        assertEquals(listOf("backup" to JobEnd.Failed(listOf("no space left"))), ends())
        assertEquals("it ran, so not again tonight", JobRecord(phone.now), rig.record())
        assertFalse(rig.up())
    }

    @Test
    fun anothersRunIsNotItsOwn() {
        val rig = rig()
        rig.fire()
        val run = rig.awaitRun()
        agent.state("another", Wire.JOB_DONE)
        agent.state(run.ref, Wire.JOB_OVERRUN, "still at it")
        rig.awaitIdle()
        assertEquals(listOf("backup" to JobEnd.Overrun(listOf("still at it"))), ends())
    }

    @Test
    fun everyDueJobRunsInTheOneBoot() {
        val both = JobAgent(backup, sync)
        val rig = rig(both)
        rig.fire()
        both.state(rig.awaitRun(1, both).ref, Wire.JOB_DONE)
        val second = rig.awaitRun(2, both)
        assertEquals("sync", second.msg.getString("job"))
        assertNotEquals(both.runs.first().ref, second.ref)
        both.state(second.ref, Wire.JOB_DONE, job = "sync")
        rig.awaitIdle()
        assertEquals(1, boots)
        assertFalse(rig.up())
        assertEquals(listOf("backup" to JobEnd.Done, "sync" to JobEnd.Done), ends())
        both.close()
    }

    @Test
    fun aTabLeavesTheVmRunning() {
        val rig = rig()
        rig.fire()
        val run = rig.awaitRun()
        rig.awaitUp()
        // In one turn: the tab disappears before a collector can see it.
        rig.onMain {
            assertNotNull(rig.vm.features.feature(TerminalFeature::class)!!.openTab())
            assertFalse(rig.vm.jobs.unattended)
            rig.vm.tcpExtra("127.0.0.1:${desk.port}")
        }
        assertTrue(rig.vm.active.guest.value is GuestRecord.Remote)
        assertEquals(false, rig.record()?.run?.powerOff)
        agent.state(run.ref, Wire.JOB_DONE)
        rig.awaitIdle()
        assertTrue(rig.up())
        assertEquals(emptyList<JobAgent.Asked>(), agent.of(Wire.TYPE_POWEROFF))
    }

    @Test
    fun theAppInFrontGetsItsTabAndKeepsTheVm() {
        val rig = rig()
        rig.fire()
        val run = rig.awaitRun()
        rig.awaitUp()
        val activity = Activity()
        try {
            rig.onMain { AppForeground.process.onActivityStarted(activity) }
            rig.await("the shell the boot went without") { rig.tabs().size == 1 }
            agent.state(run.ref, Wire.JOB_DONE)
            rig.awaitIdle()
        } finally {
            rig.onMain { AppForeground.process.onActivityStopped(activity) }
        }
        assertTrue(rig.up())
    }

    @Test
    fun aStartByTheUserKeepsTheVm() {
        for (start in listOf<(Vm) -> Unit>({ it.start() }, {
            it.settings[KnobRegistry.startOnBoot] = true
            it.startOnPhoneBoot()
        })) {
            val rig = rig()
            phone.now += 25 * HOUR
            val before = agent.runs.size
            rig.fire()
            val run = rig.awaitRun(before + 1)
            rig.onMain { start(rig.vm) }
            agent.state(run.ref, Wire.JOB_DONE)
            rig.awaitIdle()
            assertTrue(rig.up())
            rig.close()
            rigs -= rig
        }
    }

    @Test
    fun aVmAlreadyUpIsNotPoweredOff() {
        val rig = rig()
        rig.boot()
        // Where its tab is no sign of use.
        rig.toDesk()
        rig.fire()
        agent.state(rig.awaitRun().ref, Wire.JOB_DONE)
        rig.awaitIdle()
        assertTrue(rig.up())
        assertEquals(1, boots)
        assertEquals(0, rig.local.forceStops)
        assertEquals(emptyList<JobAgent.Asked>(), agent.of(Wire.TYPE_POWEROFF))
    }

    @Test
    fun unpluggingStopsTheUnitAndRetriesSooner() {
        val rig = rig()
        rig.fire()
        val run = rig.awaitRun()
        phone.plug(false)
        rig.await("the stop") { agent.of(Wire.TYPE_JOB_STOP).isNotEmpty() }
        assertEquals(run.ref, agent.of(Wire.TYPE_JOB_STOP).first().ref)
        assertTrue("until the unit has stopped", rig.up())
        agent.state(run.ref, Wire.JOB_STOPPED)
        rig.awaitIdle()
        assertFalse(rig.up())
        assertEquals(listOf("backup" to JobEnd.Interrupted(backup)), ends())
        assertEquals(JobRecord(phone.now, tries = 1), rig.record())
        assertEquals(15 * 60_000L, phone.plans.last().single().delayMs)
    }

    /** The stop it had begun to wait for is off. */
    @Test
    fun aShortUnplugDoesNot() {
        val rig = rig()
        rig.fire()
        val run = rig.awaitRun()
        rig.onMain { phone.plug(false) }
        rig.onMain { phone.plug(true) }
        // Past the time the plug may be gone for.
        Thread.sleep(2 * FakeJobPhone.SHORT.toleranceMs)
        assertEquals(emptyList<JobAgent.Asked>(), agent.of(Wire.TYPE_JOB_STOP))
        agent.state(run.ref, Wire.JOB_DONE)
        rig.awaitIdle()
        assertEquals(listOf("backup" to JobEnd.Done), ends())
    }

    @Test
    fun aLostLinkSendsTheSameRef() {
        val rig = rig()
        rig.fire()
        val run = rig.awaitRun()
        run.conn.output.close()
        val again = rig.awaitRun(2)
        assertEquals(run.ref, again.ref)
        agent.state(run.ref, Wire.JOB_DONE)
        rig.awaitIdle()
        assertEquals(listOf("backup" to JobEnd.Done), ends())
    }

    @Test
    fun aRunWhoseAnswerIsLostIsAskedForAgainByItsRef() {
        val rig = rig()
        agent.mute = true
        rig.fire()
        val run = rig.awaitRun()
        agent.mute = false
        assertEquals(run.ref, rig.awaitRun(2).ref)
        agent.state(run.ref, Wire.JOB_DONE)
        rig.awaitIdle()
        assertEquals(listOf("backup" to JobEnd.Done), ends())
    }

    @Test
    fun anAgentThatNeverAnswersIsGivenUpOn() {
        agent.close()
        val rig = rig(lateMs = 200)
        rig.fire()
        rig.await("the giving up") { ends().isNotEmpty() }
        rig.awaitIdle()
        assertFalse(rig.up())
        assertEquals(1, rig.local.forceStops)
        assertTrue(ends().single().second is JobEnd.NotStarted)
        assertEquals(JobRecord(phone.now, tries = 1), rig.record())
    }

    @Test
    fun aRunThatOutlivesItsLimitIsGivenUpOn() {
        val short = JobAgent(backup.copy(limitMs = 1_000))
        val rig = rig(short)
        rig.fire()
        rig.awaitRun(1, short)
        rig.awaitIdle()
        assertEquals(listOf("backup" to JobEnd.Overrun(emptyList())), ends())
        assertFalse(rig.up())
        assertEquals(JobRecord(phone.now), rig.record())
        short.close()
    }

    @Test
    fun aRefusalIsToldAndTriedAgain() {
        for (code in listOf(Wire.CODE_BUSY, Wire.CODE_DISABLED, Wire.CODE_NOT_FOUND)) {
            phone.told.clear()
            val one = JobAgent(backup)
            one.refusal = code
            val rig = rig(one)
            phone.now += 25 * HOUR
            rig.fire()
            rig.awaitIdle()
            assertTrue(phone.told.single().second is JobEnd.NotStarted)
            assertFalse(rig.up())
            rig.close()
            rigs -= rig
            one.close()
        }
    }

    @Test
    fun aJobTheGuestNoLongerDeclaresIsSkippedInSilence() {
        val rig = rig()
        agent.jobs = listOf(sync)
        rig.fire()
        agent.state(rig.awaitRun().ref, Wire.JOB_DONE, job = "sync")
        rig.awaitIdle()
        assertEquals("sync", agent.runs.single().msg.getString("job"))
        assertEquals(listOf("sync" to JobEnd.Done), ends())
        assertEquals(listOf(sync), rig.vm.active.forLocal.guestJobs)
        assertFalse(rig.up())
    }

    /** The link and the config can reach a busy main thread together. */
    @Test
    fun aJobTheGuestDeclaresSinceIsRunInTheBootThatToldOfIt() {
        val rig = rig(immediate = true)
        agent.jobs = listOf(sync)
        val told = CountDownLatch(1)
        agent.onHello = { runners ->
            if (runners) {
                val held = CountDownLatch(1)
                thread(isDaemon = true) {
                    rig.onMain {
                        held.countDown()
                        // For the config to have come too. Were it shorter, this would only see less.
                        Thread.sleep(200)
                    }
                }
                held.await()
            } else {
                // The app's own stream says the same.
                told.await()
            }
        }
        rig.fire()
        try {
            agent.state(rig.awaitRun().ref, Wire.JOB_DONE, job = "sync")
            rig.awaitIdle()
        } finally {
            told.countDown()
        }
        assertEquals(listOf("sync" to JobEnd.Done), ends())
        assertEquals(1, boots)
    }

    @Test
    fun withoutItsServiceNothingBoots() {
        for (broken in listOf<(VmRig) -> Unit>({ it.refused += VmService::class.java }, { it.serviceAnswers = false })) {
            val rig = rig()
            broken(rig)
            phone.now += 25 * HOUR
            rig.fire()
            rig.await("Android's job back") { handedOver.isCompleted && rig.vm.jobs.hold.value == null }
            assertEquals(0, boots)
            assertEquals(1, rig.record()?.tries)
            rig.close()
            rigs -= rig
        }
    }

    /** On a full phone: what began then could begin again at every crash. */
    @Test
    fun aRunThatWouldntOutlastACrashIsntBegun() {
        val rig = rig()
        rig.context.commitsFail = true
        rig.fire()
        rig.await("Android's job back") { handedOver.isCompleted && rig.vm.jobs.hold.value == null }
        assertEquals(0, boots)
        assertTrue("not at once again", phone.plans.last().single().delayMs > 0)
    }

    /** The VM's own process is kept by the app's service then. */
    @Test
    fun aRefusedServiceOfTheVmsProcessChangesNothing() {
        val avf = HostedVm("avf", agent.dialer)
        val rig = rig(avf = avf)
        rig.onMain { setKnob(rig.vm.settings, rig.vm.knobs, "vmProcess", "true") }
        rig.refused += VmHostService::class.java
        rig.fire()
        agent.state(rig.awaitRun().ref, Wire.JOB_DONE)
        rig.awaitIdle()
        assertEquals(VmState.Stopped, avf.engine.state.value)
        assertEquals(listOf("backup" to JobEnd.Done), ends())
    }

    @Test
    fun aRebootMidJobIsNotRunAgain() {
        val rig = rig()
        rig.fire()
        rig.awaitRun()
        rig.onMain {
            rig.local.guestReboots++
            rig.local.state.value = VmState.Starting
        }
        rig.await("the job's end, before the guest is back") { ends().isNotEmpty() }
        rig.onMain { rig.local.state.value = VmState.Running }
        rig.awaitIdle()
        assertEquals(1, agent.runs.size)
        assertEquals(listOf("backup" to JobEnd.CutOff), ends())
        assertEquals(JobRecord(phone.now), rig.record())
        assertFalse(rig.up())
    }

    /** States that pass quicker than they're looked at leave only the count. */
    @Test
    fun aRebootNobodySawIsNotRunAgainEither() {
        val rig = rig()
        rig.fire()
        val run = rig.awaitRun()
        rig.local.guestReboots++
        run.conn.output.close()
        rig.awaitIdle()
        assertEquals(1, agent.runs.size)
        assertEquals(listOf("backup" to JobEnd.CutOff), ends())
        assertFalse(rig.up())
    }

    /** The unit ends with its guest, whose agent may still get to call that a failure. */
    @Test
    fun aStopByTheUserCutsTheJobOff() {
        val rig = rig()
        rig.fire()
        val run = rig.awaitRun()
        rig.awaitUp()
        agent.onPoweroff = {
            agent.state(run.ref, Wire.JOB_FAILED, "Terminated")
            rig.await("its end") { ends().isNotEmpty() }
            rig.local.state.value = VmState.Stopped
        }
        rig.onMain { rig.vm.stop() }
        rig.awaitIdle()
        assertEquals(listOf("backup" to JobEnd.CutOff), ends())
        assertEquals(1, boots)
        assertEquals("it counts as a run", JobRecord(phone.now), rig.record())
    }

    /** Another job is due and could run, but the user wants the VM off: Android would start the app for it at once. */
    @Test
    fun aStopByTheUserHoldsForTheOtherJobsToo() {
        val both = JobAgent(backup, sync)
        val rig = rig(both)
        rig.fire()
        rig.awaitRun(1, both)
        rig.awaitUp()
        rig.onMain { rig.vm.stop() }
        rig.awaitIdle()
        assertEquals(1, both.runs.size)
        assertEquals(listOf("backup" to JobEnd.CutOff), ends())
        assertEquals(mapOf(0 to 15 * 60_000L, 3 to 24 * HOUR), phone.plans.last().associate { it.id to it.delayMs })
        both.close()
    }

    /** It would be silent for each of them, in a boot of its own. */
    @Test
    fun anAgentThatNeverAnswersIsntBootedForTheNextJobAtOnce() {
        val both = JobAgent(backup, sync)
        both.close()
        val rig = rig(both, lateMs = 200)
        rig.fire()
        rig.await("the giving up") { ends().isNotEmpty() }
        rig.awaitIdle()
        assertEquals(mapOf(0 to 15 * 60_000L, 3 to 15 * 60_000L), phone.plans.last().associate { it.id to it.delayMs })
    }

    @Test
    fun runsBehindAnActiveRemote() {
        val rig = rig()
        rig.toDesk()
        rig.fire()
        agent.state(rig.awaitRun().ref, Wire.JOB_DONE)
        rig.awaitIdle()
        assertFalse(rig.up())
        assertTrue("the remote stays", rig.vm.state.value.up())
        assertTrue("and keeps its tab", rig.tabs().isNotEmpty())
        assertEquals(listOf("backup" to JobEnd.Done), ends())
    }

    /** With the local guest active, its state is the app's own stream's: the close of another would take the phone offline. */
    @Test
    fun sendsHostStateOnlyBehindARemote() {
        val rig = rig()
        rig.fire()
        agent.state(rig.awaitRun().ref, Wire.JOB_DONE)
        rig.awaitIdle()
        assertEquals(emptyList<JobAgent.Asked>(), agent.of(Wire.TYPE_HOST_STATE))

        rig.toDesk()
        phone.now += 25 * HOUR
        rig.fire()
        val run = rig.awaitRun(2)
        rig.await("the phone's state") { agent.of(Wire.TYPE_HOST_STATE).isNotEmpty() }
        agent.state(run.ref, Wire.JOB_DONE)
        rig.awaitIdle()
    }

    @Test
    fun withoutTheExemptionNothingIsScheduled() {
        phone.allowed = false
        val rig = rig()
        assertEquals(emptyList<PhoneJob>(), phone.plans.last())
        rig.fire()
        rig.await("Android's job back") { handedOver.isCompleted && rig.vm.jobs.hold.value == null }
        assertEquals(0, boots)

        phone.allowed = true
        rig.onMain { rig.vm.jobs.repair() }
        assertEquals(listOf(3), phone.plans.last().map { it.id })
        rig.onMain { rig.vm.settings[KnobRegistry.wakeLocks] = false }
        rig.await("nor where the phone may sleep through it") { phone.plans.last().isEmpty() }
    }

    @Test
    fun theVmsWakeLocksDecideOnItsJobsBehindARemote() {
        val rig = rig()
        rig.toDesk()
        assertEquals(listOf(3), phone.plans.last().map { it.id })
        rig.fire()
        val run = rig.awaitRun()
        rig.await("the phone kept awake for it") { rig.vm.wakeHolders.value != null }

        rig.onMain { rig.vm.active.forLocal[KnobRegistry.wakeLocks] = false }
        rig.await("the phone let go") { rig.vm.wakeHolders.value == null }

        agent.state(run.ref, Wire.JOB_DONE)
        rig.awaitIdle()
        rig.await("nothing planned") { phone.plans.last().isEmpty() }
        rig.onMain { rig.vm.active.forLocal[KnobRegistry.wakeLocks] = true }
        rig.await("a plan again") { phone.plans.last().map { it.id } == listOf(3) }
    }

    @Test
    fun aRepairOfAWholePlanLeavesItAlone() {
        val rig = rig()
        val plans = phone.plans.size
        rig.onMain { rig.vm.jobs.repair() }
        assertEquals(plans, phone.plans.size)
    }

    /** Android's idea of a network that works is not the app's. */
    @Test
    fun aJobWhoseConditionsDontHoldWaitsLongerEachTime() {
        phone.plug(false)
        val rig = rig()
        for (tries in 1..2) {
            val back = CompletableDeferred<Unit>()
            rig.onMain { rig.vm.jobs.fire(3) { back.complete(Unit) } }
            rig.await("Android's job back") { back.isCompleted && phone.plans.last().single().delayMs > 0 }
            assertEquals(JobRecord(phone.now, tries), rig.record())
            phone.now += HOUR
        }
        assertEquals(0, boots)
        assertEquals(emptyList<Pair<String, JobEnd>>(), ends())
    }

    @Test
    fun aSecondWakeWhileOneRunsIsHandedBackAtOnce() {
        val rig = rig()
        rig.fire()
        val run = rig.awaitRun()
        val back = CompletableDeferred<Unit>()
        rig.onMain {
            rig.vm.jobs.fire(3) { back.complete(Unit) }
            assertTrue(back.isCompleted)
        }
        agent.state(run.ref, Wire.JOB_DONE)
        rig.awaitIdle()
        assertEquals(1, agent.runs.size)
    }

    private val left = JobRecord(phone.now, run = JobRecord.Run("r1", reboots = 0, powerOff = true))

    private fun keep(records: Map<String, JobRecord>): (FakeContext) -> Unit = { context ->
        val prefs = SharedKnobPrefs(context.getSharedPreferences(Settings.PREFS, 0))
        prefs.write("guestJobs", JSONArray(listOf(backup.json())).toString())
        prefs.write("jobRecords", JobRecord.json(records).toString())
    }

    @Test
    fun aRecordLeftRunningIsToldOnce() {
        val rig = rig(prepare = keep(mapOf("backup" to left)))
        assertEquals(listOf("backup" to JobEnd.CutOff), ends())
        assertNull(rig.record()?.run)
        assertEquals("not again before its time", 24 * HOUR, phone.plans.last().single().delayMs)
        rig.close()
        rigs -= rig
        rig(prepare = keep(rig.vm.active.forLocal.jobRecords))
        assertEquals(1, ends().size)
    }

    /** The app again, with the VM of the last one still up in its own process. */
    private fun adopting(avf: HostedVm, record: JobRecord): VmRig {
        avf.host.start("avf", VmSettings(memoryMb = 1024, cpus = 1, network = true).parcel())
        return rig(avf = avf, heldBy = { "avf" }, prepare = keep(mapOf("backup" to record)))
    }

    @Test
    fun anAdoptedVmsJobIsResumedWithItsRef() {
        val avf = HostedVm("avf", agent.dialer)
        val rig = adopting(avf, left)
        assertEquals("r1", rig.awaitRun().ref)
        assertEquals("job backup", rig.vm.jobs.hold.value)
        assertEquals("a shell would be a use of it", emptyList<Tab>(), rig.tabs())
        agent.state("r1", Wire.JOB_DONE)
        rig.awaitIdle()
        assertEquals(VmState.Stopped, avf.engine.state.value)
        assertEquals(listOf("backup" to JobEnd.Done), ends())
    }

    /** The agent may be another since, which knows nothing of a run that the last one began. */
    @Test
    fun aRunAskedForBeforeIsNotTriedAgainWhenItsRefusedNow() {
        val avf = HostedVm("avf", agent.dialer)
        agent.refusal = Wire.CODE_NOT_FOUND
        val rig = adopting(avf, left)
        rig.awaitIdle()
        assertEquals(listOf("backup" to JobEnd.CutOff), ends())
        assertEquals("it counts as a run", JobRecord(phone.now), rig.record())
    }

    @Test
    fun anAdoptedVmThatRebootedIsCutOffAndPoweredOff() {
        val avf = HostedVm("avf", agent.dialer)
        avf.engine.guestReboots = 1
        val rig = adopting(avf, left)
        rig.awaitIdle()
        assertEquals(emptyList<JobAgent.Asked>(), agent.runs)
        assertEquals(VmState.Stopped, avf.engine.state.value)
        assertEquals(listOf("backup" to JobEnd.CutOff), ends())
    }

    @Test
    fun anAdoptedVmWhoseJobIsOverIsOnlyPoweredOff() {
        val avf = HostedVm("avf", agent.dialer)
        val rig = adopting(avf, left.copy(run = left.run!!.copy(ended = true)))
        rig.awaitIdle()
        assertEquals(emptyList<JobAgent.Asked>(), agent.runs)
        assertEquals(VmState.Stopped, avf.engine.state.value)
        assertEquals(emptyList<Pair<String, JobEnd>>(), ends())
        assertNull(rig.record()?.run)
    }

    @Test
    fun anAdoptedVmThatWasUsedStaysUp() {
        val avf = HostedVm("avf", agent.dialer)
        val rig = adopting(avf, left.copy(run = left.run!!.copy(powerOff = false)))
        rig.awaitRun()
        agent.state("r1", Wire.JOB_DONE)
        rig.awaitIdle()
        assertEquals(VmState.Running, avf.engine.state.value)
    }

    @Test
    fun theHoldLastsUntilTheVmIsDown() {
        val rig = rig()
        agent.onPoweroff = {}
        rig.fire()
        agent.state(rig.awaitRun().ref, Wire.JOB_DONE)
        rig.await("the poweroff") { agent.of(Wire.TYPE_POWEROFF).isNotEmpty() }
        rig.onMain {
            assertEquals("job backup", rig.vm.jobs.hold.value)
            assertEquals(listOf("job backup"), rig.vm.wakeHoldersHere.value?.map { it.why })
            assertFalse(rig.vm.notice.value.off)
            assertEquals("what's left, for a process that finds it", true, rig.record()?.run?.ended)
            rig.local.state.value = VmState.Stopped
        }
        rig.awaitIdle()
        assertNull(rig.record()?.run)
        rig.await("the service's end") { rig.vm.notice.value.off }
    }

    @Test
    fun whateverGoesWrongTheVmGoesOff() {
        val rig = rig()
        rig.fire()
        val run = rig.awaitRun()
        phone.broken = true
        agent.state(run.ref, Wire.JOB_DONE)
        rig.awaitIdle()
        assertFalse(rig.up())
        phone.broken = false
        assertNull("nothing is left of it", rig.record()?.run)
    }

    /** The phone isn't kept awake all night for it. */
    @Test
    fun aVmThatWontGoDownIsntWaitedForForEver() {
        val hasty = FakeJobPhone(FakeJobPhone.SHORT.copy(powerOffMs = 300))
        val rig = rig(phone = hasty)
        agent.onPoweroff = {}
        rig.fire()
        val run = rig.awaitRun()
        rig.await("the job's wake lock") { rig.vm.wakeHoldersHere.value?.any { it.why == "job backup" } == true }
        agent.state(run.ref, Wire.JOB_DONE)
        rig.awaitIdle()
        rig.await("the wake lock released") { rig.vm.wakeHoldersHere.value == null }
        assertTrue(rig.up())
        assertEquals(1, agent.of(Wire.TYPE_POWEROFF).size)
    }

    @Test
    fun anUpdateUnderWayDelaysThePowerOff() {
        agent.updates = "switching"
        val rig = rig()
        rig.fire()
        agent.state(rig.awaitRun().ref, Wire.JOB_DONE)
        rig.await("the job's end") { ends().isNotEmpty() }
        Thread.sleep(500)
        assertEquals(emptyList<JobAgent.Asked>(), agent.of(Wire.TYPE_POWEROFF))
        agent.push(JSONObject().put("type", Wire.TYPE_UPDATES).put("state", "idle"))
        rig.awaitIdle()
        assertEquals(1, agent.of(Wire.TYPE_POWEROFF).size)
        assertFalse(rig.up())
    }

    @Test
    fun anUpdateWithoutAnEndDoesntKeepTheVm() {
        agent.updates = "switching"
        val hasty = FakeJobPhone(FakeJobPhone.SHORT.copy(updatesMs = 300))
        val rig = rig(phone = hasty)
        rig.fire()
        agent.state(rig.awaitRun().ref, Wire.JOB_DONE)
        rig.awaitIdle()
        assertFalse(rig.up())
    }

    @Test
    fun theRunnersHelloServesNoQuestions() {
        val rig = rig()
        rig.fire()
        agent.state(rig.awaitRun().ref, Wire.JOB_DONE)
        rig.awaitIdle()
        val runners = agent.hellos.map { it.getJSONObject("features") }.single { !it.has(Wire.FEATURE_FORWARD) }
        assertEquals(setOf("control", "host", "jobs"), runners.keys().asSequence().toSet())
    }

    @Test
    fun aCheckpointIsRefusedWhileAJobRuns() {
        val rig = rig()
        rig.fire()
        val run = rig.awaitRun()
        rig.onMain { rig.vm.checkpoints.take() }
        rig.await("the refusal") { rig.vm.checkpoints.state.value.failure != null }
        assertTrue(rig.up())
        assertTrue(rig.vm.checkpoints.state.value.failure.orEmpty(), "job backup" in rig.vm.checkpoints.state.value.failure.orEmpty())
        agent.state(run.ref, Wire.JOB_DONE)
        rig.awaitIdle()
    }

    @Test
    fun aDiskInUseBootsNothing() {
        val rig = rig()
        val free = CompletableDeferred<Unit>()
        rig.onMain {
            rig.vm.debugScope.launch {
                rig.vm.active.holdDisk(claim = false) {
                    free.await()
                    true
                }
            }
        }
        rig.fire()
        rig.await("Android's job back") { handedOver.isCompleted && rig.vm.jobs.hold.value == null }
        free.complete(Unit)
        rig.await("the disk's release") { !rig.vm.active.diskHeld.value }
        assertFalse("nor once it's free", rig.up())
        assertEquals(1, rig.record()?.tries)
    }

    /** Each chunk of the new disk would be refused from then on. */
    @Test
    fun aProvisionUnderWayIsWaitedFor() {
        val part = File(files, "disk.img.part").apply { writeText("half") }
        val rig = rig()
        rig.fire()
        rig.await("Android's job back") { handedOver.isCompleted && rig.vm.jobs.hold.value == null }
        assertEquals(0, boots)
        assertEquals(1, rig.record()?.tries)

        // One that was given up.
        assertTrue(part.setLastModified(System.currentTimeMillis() - HOUR))
        phone.now += HOUR
        rig.fire()
        rig.awaitRun()
    }

    /** A start would only find that VM, which is the user's, and the job's end would power it off. */
    @Test
    fun aVmTheAppCantReachIsLeftAlone() {
        val avf = HostedVm("avf", agent.dialer)
        avf.port.connects = false
        avf.host.start("avf", VmSettings(memoryMb = 1024, cpus = 1, network = true).parcel())
        val rig = rig(avf = avf, heldBy = { "avf" })
        avf.later.elapse(HostedEngine.CONNECT_MS)
        rig.await("its giving up") { rig.vm.state.value is VmState.Failed }
        avf.port.connects = true
        rig.fire()
        rig.await("Android's job back") { handedOver.isCompleted && rig.vm.jobs.hold.value == null }
        assertEquals(emptyList<JobAgent.Asked>(), agent.runs)
        assertEquals(VmState.Running, avf.engine.state.value)
        assertEquals(1, rig.record()?.tries)
    }

    @Test
    fun aRemotesJobsAreIgnored() {
        val other = JobAgent(sync)
        val rig = rig()
        rig.onMain { rig.vm.tcpExtra("127.0.0.1:${other.port}") }
        rig.await("the remote's config") { rig.vm.control.config.value?.jobs == listOf(sync) }
        assertEquals(listOf(backup), rig.vm.active.forLocal.guestJobs)
        assertEquals(emptyList<GuestJob>(), rig.vm.settings.guestJobs)
        assertEquals(listOf(3), phone.plans.last().map { it.id })
        other.close()
    }

    @Test
    fun theDumpSaysWhatRunsAndWhatsNext() {
        val rig = rig()
        assertEquals("jobs allowed=true running=none next=backup@2023-11-14T22:13:20Z", rig.onMain { rig.vm.jobs.line() })
        rig.fire()
        val run = rig.awaitRun()
        assertEquals("jobs allowed=true running=backup next=backup@2023-11-15T22:13:20Z", rig.onMain { rig.vm.jobs.line() })
        assertNotNull(rig.onMain { rig.vm.debugDump(null, 1) }.firstOrNull { it.startsWith("jobs allowed=true running=backup") })
        agent.state(run.ref, Wire.JOB_DONE)
        rig.awaitIdle()
    }
}
