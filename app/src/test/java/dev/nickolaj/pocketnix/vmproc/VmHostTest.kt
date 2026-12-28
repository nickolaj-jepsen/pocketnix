package dev.nickolaj.pocketnix.vmproc

import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.engine.Launched
import dev.nickolaj.pocketnix.engine.VmSettings
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.lang.reflect.Modifier
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The process that holds the VM, called as a client's process calls it but for binder in between. */
class VmHostTest {
    private val engine = HostEngine(AgentDialer { throw IOException("nobody listens yet") })
    private val crossing = JvmCrossing()
    private val later = FakeLater()
    private val host = VmHost(listOf(engine), crossing, later, pid = 42)
    private val settings = VmSettings(memoryMb = 1024, cpus = 1, network = true)

    private fun start() = host.start(engine.id, settings.parcel())

    private fun notice(wake: String?) = HostNoticeParcel().also {
        it.title = "VM running"
        it.text = "Phone: running"
        it.name = "Phone"
        it.stop = "Stop"
        it.wake = wake
    }

    @Test
    fun anEngineErrorCrossesAsAMessage() {
        engine.startFails = NoClassDefFoundError("no such part")
        assertEquals("no such part", assertThrows(IllegalStateException::class.java) { start() }.message)
        engine.startFails = null
        start()
        assertEquals("nobody listens yet", assertThrows(IllegalStateException::class.java) { host.dial() }.message)
        assertThrows(IllegalStateException::class.java) { host.start("no-engine", settings.parcel()) }
    }

    @Test
    fun aNewClientReplacesTheOld() {
        start()
        val old = FakeClient()
        host.attach(old)
        assertEquals(listOf(VmStatusParcel.RUNNING), old.states.map { it.state })
        assertEquals(42, old.states.single().pid)
        val new = FakeClient(settings.copy(memoryMb = 2048))
        host.attach(new)
        host.setNotice(notice("a build"))
        engine.reboot()
        assertEquals("the new one's settings", 2048, engine.given.last().memoryMb)
        await("the reboot's end") { new.states.last().state == VmStatusParcel.RUNNING && new.states.any { it.state == VmStatusParcel.STARTING } }
        assertEquals("told nothing more", 1, old.states.size)
        old.die()
        assertEquals("the old one's end is nobody's loss", "Phone: running", host.notice.value?.text)
    }

    @Test
    fun everyBootIsToldHoweverShort() {
        start()
        val client = FakeClient()
        host.attach(client)
        repeat(3) { engine.reboot() }
        await("the last boot") { client.states.last().guestReboots == 3 && client.states.last().state == VmStatusParcel.RUNNING }
        assertEquals(3, client.states.count { it.state == VmStatusParcel.STARTING })
    }

    @Test
    fun aFailureLikeTheLastIsToldAgain() {
        engine.startsAs = VmState.Starting
        val client = FakeClient()
        host.attach(client)
        for (times in 1..3) {
            start()
            engine.state.value = VmState.Failed("no disk")
            await("failure $times") { client.states.count { it.state == VmStatusParcel.FAILED } == times }
            assertEquals("no disk", client.states.last().failure)
        }
    }

    /** The process may end on [VmHost.state]'s word, and its client would take that for a crash. */
    @Test
    fun theClientHearsOfTheEndFirst() {
        start()
        val then = CopyOnWriteArrayList<VmState>()
        host.attach(object : IVmClient.Stub() {
            override fun onState(status: VmStatusParcel) {
                if (status.state == VmStatusParcel.STOPPED) then += host.state.value
            }

            override fun settings(): VmSettingsParcel = settings.parcel()
        })
        host.forceStop()
        await("the word of it") { then.isNotEmpty() }
        assertEquals(VmState.Running, then.first())
    }

    @Test
    fun aRebootWithTheClientGoneUsesTheLastSettings() {
        start()
        val client = FakeClient(settings.copy(memoryMb = 2048))
        host.attach(client)
        engine.reboot()
        client.die()
        engine.reboot()
        assertEquals(listOf(1024, 2048, 2048), engine.given.map { it.memoryMb })
        assertEquals(VmState.Running, engine.state.value)
    }

    @Test
    fun aClientThatWontSayItsSettingsHoldsUpNoBoot() {
        start()
        host.attach(object : IVmClient.Stub() {
            override fun onState(status: VmStatusParcel) = Unit

            override fun settings(): VmSettingsParcel = error("not now")
        })
        engine.reboot()
        assertEquals(settings, engine.given.last())
    }

    @Test
    fun theWakeLockOutlivesTheClientOnlyABit() {
        start()
        val client = FakeClient()
        host.attach(client)
        host.setNotice(notice("a build"))
        assertEquals("a build", host.wake.value)
        client.die()
        assertNull("the fallback", host.notice.value)
        later.pass(VmHost.CLIENT_GRACE_MS - 1)
        assertEquals("a build", host.wake.value)
        later.pass(1)
        assertNull(host.wake.value)
    }

    @Test
    fun aClientThatComesBackKeepsTheWakeLockUntilItKnowsBetter() {
        start()
        val client = FakeClient()
        host.attach(client)
        host.setNotice(notice("a build"))
        client.die()
        host.attach(FakeClient())
        host.setNotice(notice(null))
        assertEquals("its guest's agent hasn't said yet", "a build", host.wake.value)
        host.setNotice(notice("a backup"))
        assertEquals("a backup", host.wake.value)
        host.setNotice(notice(null))
        assertNull(host.wake.value)
    }

    @Test
    fun consoleInputWithNoVmIsDropped() {
        start()
        val app = crossing.stream(host.console(false))
        app.output.write("lost".toByteArray())
        await("the input to be read, and the next awaited") { crossing.reads.get() >= 2 }
        val guest = ByteArrayOutputStream()
        engine.console.input = guest
        app.output.write("kept".toByteArray())
        await("the input") { guest.size() >= 4 }
        assertEquals("kept", guest.toString())
        app.close()
    }

    @Test
    fun aReplayedConsoleStartsWithWhatWasSaid() {
        start()
        engine.console.append("booting\n")
        val replayed = crossing.stream(host.console(true))
        val live = crossing.stream(host.console(false))
        val read = ByteArray(8)
        assertEquals(8, replayed.input.readNBytes(read, 0, 8))
        assertEquals("booting\n", String(read))
        engine.console.append("login: \n")
        assertEquals("login: \n", String(live.input.readNBytes(8)))
        assertEquals("login: \n", String(replayed.input.readNBytes(8)))
        replayed.close()
        live.close()
    }

    @Test
    fun aProcessAboutToEndTakesNoStart() {
        start()
        assertFalse("not while its VM is up", host.retire())
        assertTrue("so a start still finds it", start())
        host.forceStop()
        assertTrue(host.retire())
        assertFalse(start())
        assertEquals(1, engine.starts)
    }

    @Test
    fun anUnconfirmedVmKeepsTheProcess() {
        fun done(up: Boolean = false, diskHeld: Boolean = false, hadVm: Boolean = false, abandoned: Boolean = false, downMs: Long = 0) = VmHost.done(up, diskHeld, hadVm, abandoned, downMs)
        assertFalse(done(diskHeld = true, hadVm = true, abandoned = true, downMs = 59_999))
        assertTrue("which is the cure for a stuck one", done(diskHeld = true, hadVm = true, downMs = 60_000))
        assertFalse("its client may not have heard", done(hadVm = true, downMs = 1_999))
        assertTrue("its VM has ended", done(hadVm = true, downMs = 2_000))
        assertTrue("and its client has heard", done(hadVm = true, abandoned = true))
        assertTrue("nobody's left to start one", done(abandoned = true))
        assertFalse("a start is on its way", done(downMs = 29_999))
        assertTrue("no start came", done(downMs = 30_000))
        assertFalse(done(up = true, hadVm = true, abandoned = true, downMs = 60_000))
    }

    @Test
    fun everySettingCrosses() {
        // Each differs from its default.
        val all = VmSettings(memoryMb = 3072, cpus = 1, network = true, gpu = true, audio = true, guestRam = false, gui = false)
        assertEquals(all, all.parcel().settings())
        assertEquals(fields(VmSettings::class.java), fields(VmSettingsParcel::class.java))
        val none = VmSettings(memoryMb = 512, cpus = 0, network = false, gpu = false, audio = false, guestRam = true, gui = true)
        assertEquals(none, none.parcel().settings())
    }

    @Test
    fun everythingLaunchedCrosses() {
        for (mark in 0 until 4) {
            val launched = Launched(gpu = "gpu$mark", gpuAsked = mark == 0, gpuRefused = mark == 1, guestRam = mark == 2, virtioSnd = mark == 3, memoryMb = 1024 + mark, cpus = 4 + mark)
            assertEquals(launched, launched.parcel().launched())
        }
        assertEquals(fields(Launched::class.java), fields(LaunchedParcel::class.java))
    }

    private fun fields(of: Class<*>) = of.declaredFields.filterNot { Modifier.isStatic(it.modifiers) }.associate { it.name to it.type }
}
