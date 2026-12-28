package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.Requirement
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.engine.disk.DiskImage
import dev.nickolaj.pocketnix.gui.StopStep
import dev.nickolaj.pocketnix.gui.stopQuestion
import dev.nickolaj.pocketnix.gui.stopStep
import dev.nickolaj.pocketnix.provision.diskInUse
import dev.nickolaj.pocketnix.service.HostStop
import dev.nickolaj.pocketnix.service.NoticeHost
import dev.nickolaj.pocketnix.service.hostNotice
import dev.nickolaj.pocketnix.service.hostText
import dev.nickolaj.pocketnix.service.keeperText
import dev.nickolaj.pocketnix.service.tileGuest
import dev.nickolaj.pocketnix.service.vmNotice
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Stop, the tile, the notification and the phone's boot act on the active guest, and never reach past it. */
class ActiveGuestControlsTest {
    private val files = Files.createTempDirectory("guest-controls").toFile()
    private val phone = RigAgent()
    private val desk = RigAgent()
    private val rig = GuestRig(files, phone.dialer)
    private val deskRecord = GuestRecord.Remote("desk", "Desk", GuestRecord.Transport.TCP, "desk.lan", 9100, "", "", null)

    private fun local(phase: VmPhase) = GuestStatus(phase, boots = true)

    private fun remote(phase: VmPhase) = GuestStatus(phase, boots = false)

    @After
    fun tearDown() {
        rig.close()
        phone.close()
        desk.close()
        files.deleteRecursively()
    }

    /** The local VM up, and the remote active in front of it. */
    private fun localBehindRemote() {
        rig.onHost { rig.active.start() }
        rig.await("the local guest's tab") { phone.tabsOpened.get() == 1 }
        rig.onHost { rig.active.tcpExtra("127.0.0.1:${desk.port}") }
        rig.await("the remote's tab") { desk.tabsOpened.get() == 1 }
    }

    @Test
    fun stopOnARemoteDisconnectsAndLeavesTheLocalEngineAlone() {
        localBehindRemote()
        rig.onHost { rig.active.stop() }

        rig.await("the remote stopped") { rig.active.engine.value.state.value == VmState.Stopped }
        rig.await("the link down") { rig.control.link.value == dev.nickolaj.pocketnix.agent.ControlChannel.Link.Down }
        rig.await("its tab's stream ended") { desk.tabsEnded.get() == 1 }
        assertFalse("the remote wasn't asked to power off", "poweroff" in desk.asked)
        assertFalse("nor the local guest", "poweroff" in phone.asked)
        assertEquals(VmState.Running, rig.local.state.value)
        assertEquals(0, rig.local.forceStops)
        assertEquals("the remote stays active", deskRecord.transport, (rig.store.active.value as GuestRecord.Remote).transport)
    }

    @Test
    fun stoppingTheLocalVmBehindARemoteLeavesItConnected() {
        localBehindRemote()
        val up = rig.control.link.value
        val stopping = CopyOnWriteArrayList<Boolean>()
        rig.launch { rig.active.stopping.collect { stopping += it } }
        rig.onHost {
            rig.active.stopLocal {
                rig.local.state.value = VmState.Stopped
                true
            }
        }
        assertEquals(VmState.Stopped, rig.active.local.state.value)
        assertEquals("no hard stop", 0, rig.local.forceStops)
        assertEquals("the same connection", up, rig.control.link.value)
        assertEquals(VmState.Running, rig.active.engine.value.state.value)
        assertEquals(0, desk.tabsEnded.get())
        assertEquals("it says nothing of the active guest", listOf(false), stopping.toList())
    }

    @Test
    fun stopOnTheLocalGuestPowersItOff() {
        rig.onHost { rig.active.start() }
        rig.await("the link") { phone.controlOpened.get() >= 1 && rig.control.link.value is dev.nickolaj.pocketnix.agent.ControlChannel.Link.Up }
        // The fake answers but no guest powers off: the engine's state ends the wait.
        rig.onHost {
            rig.active.stop()
        }
        rig.await("the ask") { "poweroff" in phone.asked }
        rig.local.state.value = VmState.Stopped
        rig.await("the stop's end") { !rig.active.stopping.value }
        assertEquals("no hard stop", 0, rig.local.forceStops)
    }

    private val pixel = NoticeHost(GuestRecord.LOCAL_ID, "Pixel", local(VmPhase.Running("box")))
    private val deskUp = NoticeHost("desk", "Desk", remote(VmPhase.Running("box")))
    private val srv = NoticeHost("srv", "Srv", remote(VmPhase.Booting))

    private fun notice(vararg up: NoticeHost, front: String = GuestRecord.LOCAL_ID, watched: List<NoticeHost> = emptyList(), work: String? = null) = vmNotice(up.toList(), front, "Pixel", watched, work)

    @Test
    fun theNotificationHasALineWithItsStateForEachHost() {
        val several = notice(pixel, deskUp, srv)
        assertEquals(listOf("Pixel · Running", "Desk · Connected", "Srv · Connecting"), several.text.lines())
        assertEquals("VM running, connected to Desk, Srv connecting", several.title)
        assertEquals("Connected to Desk", notice(deskUp).title)
        assertEquals("a name keeps its spelling", "srv connecting", notice(srv.copy(name = "srv")).title)
        val refused = notice(deskUp.copy(status = remote(VmPhase.Refused("too old"))))
        assertTrue(refused.text, refused.text.startsWith("Desk · Refused") && "too old" in refused.text)
    }

    @Test
    fun aLineThatOnlyRepeatsTheTitleIsLeftOut() {
        assertEquals("", notice(deskUp).text)
        assertEquals("", notice(pixel).text)
        val watched = deskUp.copy(status = remote(VmPhase.Stopped), watched = "Disconnected · notifications on")
        assertEquals("beside another it stays", listOf("Pixel · Running", "Desk · Disconnected · notifications on"), notice(pixel, watched = listOf(watched)).text.lines())
        assertEquals("awake for a build", keeperText("", "awake for a build"))
        assertEquals("Pixel · Running\nawake for a build", keeperText("Pixel · Running", "awake for a build"))
    }

    @Test
    fun theNotificationsButtonsNameWhatTheyStop() {
        fun stops(vararg up: NoticeHost, front: String) = notice(*up, front = front).stops.map { it.id to it.label }
        val (vm, desk) = (GuestRecord.LOCAL_ID to "Stop VM") to ("desk" to "Disconnect Desk")
        assertEquals("the VM's whatever is in front", listOf(vm, desk), stops(pixel, deskUp, srv, front = "desk"))
        assertEquals("the only machine's", listOf(vm, desk), stops(pixel, deskUp, front = GuestRecord.LOCAL_ID))
        assertEquals("of several behind, none", listOf(vm), stops(pixel, deskUp, srv, front = GuestRecord.LOCAL_ID))
        assertEquals(listOf(desk), stops(deskUp, front = "other"))
    }

    @Test
    fun theServiceEndsWithTheLastHost() {
        assertTrue(notice().off)
        assertFalse(notice(pixel).off)
        assertFalse(notice(deskUp).off)
    }

    @Test
    fun theHostsNoticeIsOfTheVmWhateverIsInFront() {
        val pixel = GuestRecord.Local("Pixel", "avf")
        val running = hostNotice(pixel, local(VmPhase.Running("box")), wake = "awake for a build")
        assertEquals("VM running", running.title)
        assertEquals("Stop VM", running.stop)
        assertEquals("awake for a build", running.wake)
        assertNull(hostNotice(pixel, local(VmPhase.Stopped)).stop)
    }

    @Test
    fun theHostNamesItsGuestWithoutTheApp() {
        val notice = hostNotice(GuestRecord.Local("Pixel", "avf"), local(VmPhase.Running("box")))
        assertEquals(notice.text, hostText(notice, "Pixel", null))
        assertEquals("Pixel: running. Open pocketnix to reconnect\nawake", hostText(null, "Pixel", "awake"))
        assertFalse("before the app has said anything", "reconnect" in hostText(null, null, null))
    }

    /** The app's process has just found the VM running, and its agent isn't reached yet. */
    @Test
    fun aStopRightAfterAdoptingWaitsForTheAgent() {
        var reachable = false
        val dialer = AgentDialer { if (reachable) phone.dialer.dial() else throw IOException("not yet") }
        GuestRig(Files.createTempDirectory("guest-adopted").toFile(), dialer).use { found ->
            found.local.ownProcess = true
            found.onHost {
                found.active.start()
                found.active.stop()
            }
            assertEquals("not stopped hard yet", 0, found.local.forceStops)
            reachable = true
            found.await("the ask") { "poweroff" in phone.asked }
            found.local.state.value = VmState.Stopped
            found.await("the stop's end") { !found.active.stopping.value }
            assertEquals("no hard stop", 0, found.local.forceStops)
        }
    }

    /** The VM is off for it, and there's nothing of it to stop. */
    @Test
    fun workOnTheDiskKeepsTheService() {
        val working = notice(work = "Making a checkpoint")
        assertFalse(working.off)
        assertEquals(emptyList<HostStop>(), working.stops)
        assertEquals("Making a checkpoint", working.title)
        assertTrue(working.text, "Pixel" in working.text && "Making a checkpoint" in working.text)
        val beside = notice(deskUp, work = "Making a checkpoint")
        assertEquals("a machine's line and button stay", listOf("Desk · Connected", "Pixel · Making a checkpoint"), beside.text.lines())
        assertEquals(listOf("desk"), beside.stops.map { it.id })
    }

    @Test
    fun theTileStandsForThePhonesVmWhereOneIsSetUp() {
        val pixel = GuestRecord.Local("Pixel", "avf")
        val guests = listOf(pixel, deskRecord)
        val disk = Requirement(DiskImage.REQUIREMENT, false, "no disk")
        val grant = Requirement("vm-permission", false, "grant it")
        fun tileOf(verdict: Verdict, front: GuestRecord = deskRecord) = tileGuest(guests, front, verdict)
        assertEquals("behind a machine", pixel, tileOf(Verdict.Ready))
        assertEquals("one that lacks a grant is set up", pixel, tileOf(Verdict.NeedsSetup(listOf(grant, disk.copy(satisfied = true)))))
        assertEquals(deskRecord, tileOf(Verdict.NeedsSetup(listOf(grant, disk))))
        assertEquals(deskRecord, tileOf(Verdict.CantRunHere(listOf(grant))))
        assertEquals("with nothing else to stand for", pixel, tileOf(Verdict.NeedsSetup(listOf(disk)), front = pixel))
    }

    @Test
    fun aStopThatLosesNothingIsNotAskedAbout() {
        for (power in listOf(true, false)) assertNull(stopQuestion(emptyList(), terminals = false, power = power, keepsTerminals = true, name = "Desk"))
    }

    @Test
    fun aStopWithATerminalRunningOrAWindowOpenIsAskedAbout() {
        for (power in listOf(true, false)) {
            assertNotNull(stopQuestion(emptyList(), terminals = true, power = power, keepsTerminals = true, name = "Desk"))
            assertTrue("Firefox" in stopQuestion(listOf("Firefox"), terminals = false, power = power, keepsTerminals = true, name = "Desk")!!.text)
        }
    }

    @Test
    fun aQuestionLeftUnansweredStopsNothing() {
        assertEquals(StopStep.STOP, stopStep(asks = false, recreated = false))
        assertEquals(StopStep.LEAVE, stopStep(asks = false, recreated = true))
        for (recreated in listOf(true, false)) assertEquals(StopStep.ASK, stopStep(asks = true, recreated))
    }

    @Test
    fun aStopWithoutPowerAsksAboutDisconnecting() {
        val questions = listOf(true, false).map { stopQuestion(emptyList(), terminals = true, power = false, keepsTerminals = it, name = "Desk")!! }
        assertEquals(listOf("Disconnect from Desk?"), questions.map { it.title }.distinct())
        assertEquals("one for each fate of its terminals", listOf(false, true), questions.map { "Its terminals end." in it.text })
    }

    @Test
    fun aStopNamesTheHostAndWhatEnds() {
        val question = stopQuestion(listOf("Firefox", "Inkscape"), terminals = true, power = true, keepsTerminals = true, name = "Phone VM")!!
        assertEquals("Stop Phone VM?", question.title)
        assertEquals("It shuts down. Its terminals end. Its windows close: Firefox, Inkscape.", question.text)
    }

    @Test
    fun aStopWithOnlyWindowsOpenSaysNothingOfTerminals() {
        for (power in listOf(true, false)) assertFalse("terminals" in stopQuestion(listOf("Firefox"), terminals = false, power = power, keepsTerminals = false, name = "Phone VM")!!.text)
    }

    @Test
    fun thePhonesBootStartsOnlyTheLocalVm() {
        rig.store.put(deskRecord)
        rig.onHost { rig.active.activate(deskRecord.id) }
        rig.onHost { rig.active.stop() }
        rig.await("the remote stopped") { rig.active.engine.value.state.value == VmState.Stopped }

        assertTrue(rig.onHost { rig.active.startLocal() })

        assertEquals(VmState.Running, rig.local.state.value)
        assertEquals("the active guest stays", deskRecord.id, rig.store.active.value.id)
        assertEquals("and isn't connected", VmState.Stopped, rig.active.engine.value.state.value)
        assertTrue("what keeps the VM alive started", rig.keptAlive > 0)
    }

    /** Provision looks at the disk's own VM, which may run behind a remote that has no disk. */
    @Test
    fun theDiskIsInUseBehindARemote() {
        localBehindRemote()
        assertFalse(diskInUse(rig.active.engine.value))
        assertTrue(diskInUse(rig.active.local))
    }

    /** A machine that doesn't answer: the record stays active and says why, with no power over anything. */
    @Test
    fun anSshRecordNothingAnswersFailsClearly() {
        val port = java.net.ServerSocket(0).use { it.localPort }
        val ssh = deskRecord.copy(id = "ssh-desk", transport = GuestRecord.Transport.SSH, host = "127.0.0.1", port = port, user = "me")
        rig.store.put(ssh)
        assertTrue(rig.onHost { rig.active.activate(ssh.id) })

        assertEquals(ssh, rig.store.active.value)
        rig.await("the connection refused") { rig.active.engine.value.state.value is VmState.Failed }
        assertEquals(emptyList<String>(), rig.active.engine.value.requirements(rig.context).map { it.id })
        assertFalse(rig.active.capabilities.value.power)
    }

    /** A release build holds no plain TCP, whatever the list says. */
    @Test
    fun aTcpRecordInAReleaseBuildConnectsNothing() {
        GuestRig(Files.createTempDirectory("tcp-release-engine").toFile(), phone.dialer, debug = false).use { release ->
            release.store.put(deskRecord)
            release.onHost { release.active.activate(deskRecord.id) }
            assertTrue(release.active.engine.value.state.value is VmState.Failed)
            assertEquals(null, release.active.engine.value.dialer)
        }
    }

    @Test
    fun anEditReachesARemoteAtItsNextStart() {
        val agent = RigAgent()
        try {
            val record = deskRecord.copy(host = "127.0.0.1", port = desk.port)
            rig.store.put(record)
            rig.onHost { rig.active.activate(record.id) }
            rig.await("the first agent") { desk.controlOpened.get() >= 1 }

            rig.onHost { rig.active.edit(record.copy(name = "Renamed", port = agent.port)) }
            assertEquals("Renamed", rig.store.active.value.name)
            assertEquals("not while connected", 0, agent.controlOpened.get())

            rig.onHost { rig.active.stop() }
            rig.await("the stop") { rig.active.engine.value.state.value == VmState.Stopped && !rig.active.stopping.value }
            rig.onHost { rig.active.start() }
            rig.await("the edited agent") { agent.controlOpened.get() >= 1 }
        } finally {
            agent.close()
        }
    }

    @Test
    fun aSwitchWaitsWhileItsBlocked() {
        val blockedRig = GuestRig(Files.createTempDirectory("guest-blocked").toFile(), phone.dialer, blocker = { "a setup is under way" })
        blockedRig.use {
            it.store.put(deskRecord)
            assertFalse(it.onHost { it.active.activate(deskRecord.id) })
            assertEquals(GuestRecord.LOCAL_ID, it.store.active.value.id)
        }
    }
}
