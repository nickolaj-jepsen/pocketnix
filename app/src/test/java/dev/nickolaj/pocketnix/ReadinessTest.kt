package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.Requirement
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.engine.disk.DiskImage
import dev.nickolaj.pocketnix.managed.Selections
import dev.nickolaj.pocketnix.service.TileTap
import dev.nickolaj.pocketnix.service.tileTap
import dev.nickolaj.pocketnix.ui.shell.Focus
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Whether a guest can start, and that each way of starting one goes by that. [SetupOptionsTest] has the main screen. */
class ReadinessTest {
    private val files = Files.createTempDirectory("readiness").toFile()
    private val phone = RigAgent()
    private val desk = RigAgent()
    private val rig = VmRig(files, phone.dialer)
    private val deskRecord = GuestRecord.Remote("desk", "Desk", GuestRecord.Transport.TCP, "127.0.0.1", desk.port, "", "", null)

    @After
    fun tearDown() {
        rig.close()
        phone.close()
        desk.close()
        files.deleteRecursively()
    }

    private val feature = Requirement("avf.feature", true, "no AVF")
    private val grant = Requirement("avf.grant.manage", false, "grant it")
    private val disk = Requirement(DiskImage.REQUIREMENT, false, "set one up")
    private val tcp = Requirement("remote.tcp", false, "not in this build")

    @Test
    fun theVerdictFollowsTheGuestItsEngineAndWhatItNeeds() {
        class Case(val what: String, val local: Boolean, val runnable: Boolean, val needs: List<Requirement>, val verdict: Verdict)
        val met = feature
        val cases = listOf(
            Case("nothing needed", true, true, emptyList(), Verdict.Ready),
            Case("all met", true, true, listOf(met), Verdict.Ready),
            Case("grants and a disk to go", true, true, listOf(met, grant, disk), Verdict.NeedsSetup(listOf(met, grant, disk))),
            Case("no engine for it here", true, false, listOf(met, grant, disk), Verdict.CantRunHere(listOf(grant, disk))),
            Case("nothing left to need", true, false, listOf(met), Verdict.Ready),
            Case("a remote", false, false, emptyList(), Verdict.Ready),
            Case("a remote out of this build's reach", false, false, listOf(tcp), Verdict.Unreachable(listOf(tcp)))
        )
        for (c in cases) assertEquals(c.what, c.verdict, verdictOn(c.local, up = false, c.runnable) { c.needs })
    }

    @Test
    fun setupKeepsTheDiskApartFromTheRest() {
        val v = Verdict.NeedsSetup(listOf(feature, grant, disk))
        assertEquals(listOf(grant, disk), v.unmet)
        assertEquals(listOf(grant), v.grants)
        assertEquals(disk, v.disk)
    }

    /** Asking AVF can hang, so a guest that's up, whose answer changes nothing, isn't asked about. */
    @Test
    fun aGuestThatsUpIsReadyUnasked() {
        for (local in listOf(true, false)) assertEquals(Verdict.Ready, verdictOn(local, up = true, runnable = false) { error("asked") })
    }

    @Test
    fun aCheckAsksTheEngineOnceOnTheMainThread() {
        rig.onMain {
            // In one turn of the main thread: the verdict's own first reading may still be to come.
            val before = rig.local.askedOn.size
            rig.vm.readiness.check()
            assertEquals(1, rig.local.askedOn.size - before)
            assertEquals(setOf(Thread.currentThread()), rig.local.askedOn.toSet())
        }
    }

    @Test
    fun aVmWithoutADiskIsntSetUpWhicheverGuestIsActive() {
        rig.onMain {
            rig.vm.active.add(deskRecord)
            rig.vm.activate(deskRecord.id)
        }
        rig.await("the remote") { rig.vm.state.value == VmState.Running }
        fun word() = rig.vm.workspaces.value.first { it.id == GuestRecord.LOCAL_ID }.status.short
        rig.await("the VM") { word() == "Stopped" }
        rig.local.unmet = listOf(DiskImage.REQUIREMENT)
        rig.onMain { rig.vm.readiness.check() }
        rig.await("the missing disk") { word() == "Not set up" }
        rig.local.unmet = listOf("avf.grant.manage")
        rig.onMain { rig.vm.readiness.check() }
        rig.await("a grant is no disk") { word() == "Stopped" }
    }

    @Test
    fun aVmWhoseDiskIsOnItsWaySaysSo() = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { silent ->
        rig.local.unmet = listOf(DiskImage.REQUIREMENT)
        rig.onMain {
            rig.vm.readiness.check()
            setKnob(rig.vm.settings, rig.vm.knobs, "releaseUrl", "http://127.0.0.1:${silent.localPort}")
            rig.vm.localSession.parts.managed.install(Selections("alice", emptySet())) {}
        }
        rig.await("the word") { rig.vm.status.value.short == "Setting up" }
    }

    // --- The call a feature starts the guest with: an app's launch, the setup form ---

    @Test
    fun aFeaturesStartReturnsWhatsMissingAndStartsNothing() {
        rig.local.unmet = listOf("avf.grant.manage", DiskImage.REQUIREMENT)
        assertEquals(listOf("avf.grant.manage", DiskImage.REQUIREMENT), rig.onMain { rig.vm.startIfReady() }.map { it.id })
        assertEquals(VmState.Stopped, rig.local.state.value)
        assertEquals("the first screen says the same", listOf("avf.grant.manage", DiskImage.REQUIREMENT), rig.vm.readiness.verdict.value.unmet.map { it.id })
    }

    @Test
    fun aFeaturesStartStartsAReadyGuest() {
        assertEquals(emptyList<Requirement>(), rig.onMain { rig.vm.startIfReady() })
        assertEquals(VmState.Running, rig.local.state.value)
    }

    @Test
    fun aFeaturesStartLeavesAGuestThatsUpAlone() {
        rig.onMain { rig.vm.start() }
        rig.local.unmet = listOf("avf.grant.manage")
        assertEquals(emptyList<Requirement>(), rig.onMain { rig.vm.startIfReady() })
        assertEquals(VmState.Running, rig.local.state.value)
    }

    /** [Vm.state] may still show the guest before the switch, which mustn't pass for this one being up. */
    @Test
    fun aFeaturesStartRightAfterASwitchIsAboutTheGuestSwitchedTo() {
        rig.onMain {
            rig.vm.active.add(deskRecord)
            rig.vm.activate(deskRecord.id)
        }
        rig.await("the remote") { rig.vm.state.value == VmState.Running }
        rig.local.unmet = listOf("avf.grant.manage")
        val missing = rig.onMain {
            rig.vm.activate(GuestRecord.LOCAL_ID)
            rig.vm.startIfReady()
        }
        assertEquals(listOf("avf.grant.manage"), missing.map { it.id })
        rig.local.unmet = emptyList()
        rig.onMain {
            rig.vm.activate(deskRecord.id)
            rig.vm.activate(GuestRecord.LOCAL_ID)
            rig.vm.startIfReady()
        }
        assertEquals(VmState.Running, rig.local.state.value)
    }

    // --- A start from Hosts, whichever guest is in front ---

    @Test
    fun aStartFromHostsGoesToTheLauncherForWhatsMissing() {
        rig.local.unmet = listOf(DiskImage.REQUIREMENT)
        rig.onMain { rig.vm.appUi.showConsole() }
        rig.await("the console's page") { rig.vm.strip.strip.value.focus is Focus.On }
        rig.onMain { rig.vm.appUi.startOrGo(GuestRecord.LOCAL_ID) }
        assertEquals(VmState.Stopped, rig.local.state.value)
        assertEquals(Focus.Launcher, rig.onMain { rig.vm.strip.strip.value.focus })
    }

    @Test
    fun aStartFromHostsGoesToTheGuestThatLacksSomething() {
        rig.local.unmet = listOf(DiskImage.REQUIREMENT)
        rig.onMain {
            rig.vm.active.add(deskRecord)
            rig.vm.activate(deskRecord.id)
            rig.vm.appUi.startOrGo(GuestRecord.LOCAL_ID)
        }
        assertEquals(VmState.Stopped, rig.local.state.value)
        assertEquals(GuestRecord.LOCAL_ID, rig.vm.active.guest.value.id)
        rig.await("its launcher's reason") { rig.vm.ui.requirements.value.map { it.requirement.id } == listOf(DiskImage.REQUIREMENT) }
    }

    @Test
    fun aStartFromHostsStartsAReadyGuestAndStays() {
        rig.onMain {
            rig.vm.active.add(deskRecord)
            rig.vm.activate(deskRecord.id)
            rig.vm.appUi.showGuests()
            rig.vm.appUi.startOrGo(GuestRecord.LOCAL_ID)
        }
        assertEquals(VmState.Running, rig.local.state.value)
        assertEquals(deskRecord.id, rig.vm.active.guest.value.id)
        rig.await("the sheet still there") { rig.vm.ui.dialogs.value.map { it.id } == listOf(MENU_GUESTS) }
    }

    // --- The others ---

    /** It reports the engine's own reason, where a check would say nothing to whoever scripted it. */
    @Test
    fun aScriptedStartTriesWithoutAsking() {
        rig.local.unmet = listOf("avf.grant.manage")
        rig.onMain { rig.vm.start() }
        assertEquals(VmState.Running, rig.local.state.value)
    }

    @Test
    fun theTileOpensTheAppForWhatItsFirstScreenSetsUp() {
        assertEquals(TileTap.OPEN_APP, tileTap(Verdict.NeedsSetup(listOf(disk)), up = false))
        assertEquals(TileTap.OPEN_APP, tileTap(Verdict.CantRunHere(listOf(grant)), up = false))
        assertEquals(TileTap.START, tileTap(Verdict.Ready, up = false))
        assertEquals("a start says why it fails", TileTap.START, tileTap(Verdict.Unreachable(listOf(tcp)), up = false))
        assertEquals(TileTap.STOP, tileTap(Verdict.Ready, up = true))
    }

    @Test
    fun thePhonesBootStartsTheLocalGuestWhicheverIsActive() {
        rig.onMain {
            rig.vm.active.add(deskRecord)
            rig.vm.activate(deskRecord.id)
        }
        rig.vm.settings.startOnBoot = true
        assertTrue(rig.onMain { rig.vm.startOnPhoneBoot() })
        assertEquals(VmState.Running, rig.local.state.value)
        assertEquals(deskRecord.id, rig.vm.active.guest.value.id)
        assertFalse("it's up already", rig.onMain { rig.vm.startOnPhoneBoot() })
    }

    @Test
    fun startOnBootOffStartsNothing() {
        assertFalse(rig.onMain { rig.vm.startOnPhoneBoot() })
        assertEquals(VmState.Stopped, rig.local.state.value)
    }

    @Test
    fun startOnBootWaitsForTheUserWhenThePhoneLacksSomething() {
        rig.vm.settings.startOnBoot = true
        rig.local.unmet = listOf("disk.image")
        assertFalse(rig.onMain { rig.vm.startOnPhoneBoot() })
        assertEquals(VmState.Stopped, rig.local.state.value)
    }
}
