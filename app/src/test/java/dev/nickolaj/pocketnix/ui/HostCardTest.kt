package dev.nickolaj.pocketnix.ui

import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.VmPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HostCardTest {
    private val local = GuestStatus(VmPhase.Stopped, boots = true)
    private val desk = GuestStatus(VmPhase.Stopped, boots = false)

    @Test
    fun aCardThatIsOffSaysWhatStartsIt() {
        assertEquals("Start", startLabel(local, up = false, canStart = true))
        assertEquals("Connect", startLabel(desk, up = false, canStart = true))
    }

    /** The button leads to the form, which has nothing to ask once the setup is under way. */
    @Test
    fun aVmWithoutADiskIsSetUpAndNotStarted() {
        assertEquals("Set up", startLabel(local.copy(unset = true), up = false, canStart = true))
        assertNull(startLabel(local.copy(unset = true, settingUp = true), up = false, canStart = true))
    }

    @Test
    fun aVmThisPhoneCantRunHasNoStart() = assertNull(startLabel(local, up = false, canStart = false))

    @Test
    fun oneThatIsUpHasNone() {
        assertNull(startLabel(local, up = true, canStart = true))
        assertNull(startLabel(desk, up = true, canStart = true))
    }
}
