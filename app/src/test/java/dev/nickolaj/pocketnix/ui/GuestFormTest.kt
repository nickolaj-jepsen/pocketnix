package dev.nickolaj.pocketnix.ui

import dev.nickolaj.pocketnix.core.GuestRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The edit form stores only what a record can hold. */
class GuestFormTest {
    private val local = GuestRecord.Local("This phone", "avf")
    private val desk = GuestRecord.Remote("desk", "Desk", GuestRecord.Transport.SSH, "desk.lan", 22, "me", "/run/agent.sock", "SHA256:abc")

    private fun remote(name: String = "Desk", host: String = "desk.lan", port: String = "22", user: String = "me", socket: String = "/run/agent.sock") = editedGuest(desk, name, host, port, user, socket)

    @Test
    fun aRemotesFieldsAreStoredAndItsIdAndPinKept() {
        assertEquals(
            desk.copy(name = "Box", host = "box.lan", port = 2222, user = "you", socketPath = "/s"),
            remote("Box", " box.lan ", "2222", "you", "/s")
        )
    }

    @Test
    fun aRemoteNeedsAHostAndAPort() {
        assertNull(remote(host = " "))
        for (port in listOf("", "0", "65536", "ssh")) assertNull(port, remote(port = port))
    }

    @Test
    fun anSshMachineNeedsAUserAndNoSpaces() {
        assertNull(remote(user = " "))
        assertNull(remote(host = "desk lan"))
        assertNull(remote(user = "me you"))
        val tcp = desk.copy(transport = GuestRecord.Transport.TCP, user = "")
        assertEquals("a TCP agent has no user", "desk.lan", (editedGuest(tcp, "Desk", "desk.lan", "9100", "", "") as GuestRecord.Remote).host)
    }

    @Test
    fun aRemoteWithoutANameIsCalledByItsAddress() {
        assertEquals("desk.lan:22", remote(name = " ")?.name)
    }

    @Test
    fun theLocalGuestOnlyTakesAName() {
        assertEquals(local.copy(name = "Pixel"), editedGuest(local, "Pixel", "", "", "", ""))
        assertNull(editedGuest(local, " ", "", "", "", ""))
    }
}
