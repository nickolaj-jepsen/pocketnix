package dev.nickolaj.pocketnix.ui

import dev.nickolaj.pocketnix.core.GuestRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HostCardTest {
    private val local = GuestRecord.Local("This phone", "avf")
    private val desk = GuestRecord.Remote("desk", "Desk", GuestRecord.Transport.SSH, "desk.lan", 22, "me", "", null)

    @Test
    fun aVmThisPhoneCantRunHasNoStart() {
        assertNull(powerLabel(local, up = false, canStart = false))
        assertEquals("Start VM", powerLabel(local, up = false, canStart = true))
    }

    @Test
    fun whatIsUpCanAlwaysBeStopped() {
        assertEquals("Stop VM", powerLabel(local, up = true, canStart = false))
        assertEquals("Disconnect", powerLabel(desk, up = true, canStart = true))
    }
}
