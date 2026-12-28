package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.agent.ControlChannel.Link
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.Requirement
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.core.vmPhase
import dev.nickolaj.pocketnix.gui.LaunchState
import dev.nickolaj.pocketnix.gui.splashStatus
import dev.nickolaj.pocketnix.service.notificationText
import dev.nickolaj.pocketnix.service.tileSubtitle
import dev.nickolaj.pocketnix.ui.showsRequirements
import dev.nickolaj.pocketnix.ui.statusText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VmPhaseTest {
    private fun phase(
        state: VmState = VmState.Running,
        link: Link = Link.Up("1"),
        stopping: Boolean = false,
        late: Boolean = false,
        answered: Boolean = false,
        hostname: String? = "box"
    ) = vmPhase(state, link, stopping, late, answered, hostname)

    private fun local(phase: VmPhase) = GuestStatus(phase, boots = true)

    @Test
    fun stoppingWinsOverRunning() {
        assertEquals(VmPhase.Stopping, phase(stopping = true))
    }

    @Test
    fun aRebootWithAStaleLinkIsStarting() {
        assertEquals(VmPhase.Starting, phase(state = VmState.Starting, link = Link.Up("1")))
        assertEquals(VmPhase.Starting, phase(state = VmState.Starting, link = Link.Refused("too old")))
    }

    @Test
    fun aRunningGuestWithoutItsAgentIsBootingThenLate() {
        assertEquals(VmPhase.Booting, phase(link = Link.Down))
        assertEquals(VmPhase.AgentLate, phase(link = Link.Down, late = true))
    }

    @Test
    fun aGuestThatLostItsAgentIsntBooting() {
        assertEquals(VmPhase.Lost, phase(link = Link.Down, answered = true))
        assertEquals("long enough and it's late again", VmPhase.AgentLate, phase(link = Link.Down, answered = true, late = true))
        assertEquals(VmPhase.Running("box"), phase(answered = true))
        assertEquals("the next boot starts over", VmPhase.Starting, phase(state = VmState.Starting, link = Link.Down, answered = true))
    }

    @Test
    fun aRefusingAgentIsNeverLate() {
        assertEquals(VmPhase.Refused("too old"), phase(link = Link.Refused("too old"), late = true))
    }

    @Test
    fun anEmptyHostnameIsNone() {
        assertEquals(VmPhase.Running("box"), phase())
        assertEquals(VmPhase.Running(null), phase(hostname = ""))
        assertEquals(VmPhase.Running(null), phase(hostname = null))
    }

    @Test
    fun theNotificationSaysWhyAndTheTileOnlyThat() {
        val refused = local(VmPhase.Refused("too old"))
        assertTrue(notificationText(refused).contains("too old"))
        assertEquals("Refused", tileSubtitle(refused))
        assertNotEquals(notificationText(local(VmPhase.Booting)), notificationText(local(VmPhase.AgentLate)))
        assertNotEquals(tileSubtitle(local(VmPhase.Booting)), tileSubtitle(local(VmPhase.AgentLate)))
    }

    @Test
    fun everySurfaceSaysWhyTheAgentRefused() {
        val refused = local(VmPhase.Refused("too old"))
        assertTrue(statusText(refused).contains("too old"))
        assertTrue(splashStatus("Foot", refused, true, true, LaunchState.Pending).text.contains("too old"))
    }

    @Test
    fun theSetupFormShowsWhileTheVmIsOffAFailedStartIncluded() {
        val missing = listOf(Requirement("disk.image", satisfied = false, fix = "set it up"))
        assertTrue(showsRequirements(VmPhase.Stopped, missing))
        assertTrue(showsRequirements(VmPhase.Failed("No disk image yet"), missing))
        assertFalse(showsRequirements(VmPhase.Running("box"), missing))
        assertFalse(showsRequirements(VmPhase.Stopped, emptyList()))
    }

    @Test
    fun aManagedGuestsGuiOffHintNamesAnotherSwitch() {
        val running = local(VmPhase.Running("box"))
        val unmanaged = splashStatus("Foot", running, false, true, LaunchState.Pending)
        val managed = splashStatus("Foot", running, false, true, LaunchState.Pending, guiSwitch = MANAGED_GUI_SWITCH)
        assertTrue(managed.failed)
        assertNotEquals(unmanaged.text, managed.text)
    }
}
