package dev.nickolaj.pocketnix.ui

import dev.nickolaj.pocketnix.core.GuestRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HostCardTest {
    private val local = GuestRecord.Local("Phone VM", "avf")
    private val desk = GuestRecord.Remote("desk", "Desk", GuestRecord.Transport.SSH, "desk.lan", 22, "me", "", null)

    @Test
    fun aCardThatIsOffSaysWhatStartsIt() {
        assertEquals("Start", startLabel(local, up = false, canStart = true))
        assertEquals("Connect", startLabel(desk, up = false, canStart = true))
    }

    @Test
    fun aVmThisPhoneCantRunHasNoStart() = assertNull(startLabel(local, up = false, canStart = false))

    @Test
    fun oneThatIsUpHasNone() {
        assertNull(startLabel(local, up = true, canStart = true))
        assertNull(startLabel(desk, up = true, canStart = true))
    }
}
