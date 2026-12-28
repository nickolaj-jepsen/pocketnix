package dev.nickolaj.pocketnix.forward

import dev.nickolaj.pocketnix.agent.Forward
import dev.nickolaj.pocketnix.core.GuestRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PortRegistryTest {
    private val phone = GuestRecord.Local("Phone", "avf")
    private val desk = GuestRecord.Remote("desk", "Desk", GuestRecord.Transport.SSH, "desk.lan", 22, "me", "", null)

    @Test
    fun tracksTakenPortsAndIdentifiesConflictsAcrossGuests() {
        val registry = PortRegistry()
        registry.update(phone, listOf(Forward("web", 8080, 8080, lan = false, udp = false), Forward("dns", 5353, 5353, lan = false, udp = true)))

        assertEquals(setOf(8080), registry.takenTcpPorts(excludingGuest = desk.id))
        assertEquals(emptySet<Int>(), registry.takenTcpPorts(excludingGuest = phone.id))
        assertEquals(phone, registry.ownerOf(8080, udp = false, excludingGuest = desk.id))
        assertEquals(phone, registry.ownerOf(5353, udp = true, excludingGuest = desk.id))
        assertNull("same guest does not conflict with itself", registry.ownerOf(8080, udp = false, excludingGuest = phone.id))

        registry.clear(phone.id)
        assertEquals(emptySet<Int>(), registry.takenTcpPorts(excludingGuest = desk.id))
        assertNull(registry.ownerOf(8080, udp = false, excludingGuest = desk.id))
    }

    @Test
    fun aRenamedGuestStillGivesItsPortsBack() {
        val registry = PortRegistry()
        registry.update(desk, listOf(Forward("web", 8080, 8080, lan = false)))
        registry.update(desk.copy(name = "Work"), emptyList())
        assertNull(registry.ownerOf(8080, udp = false))
    }
}
