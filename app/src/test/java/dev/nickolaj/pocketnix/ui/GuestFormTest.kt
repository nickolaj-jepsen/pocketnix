package dev.nickolaj.pocketnix.ui

import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The edit form stores only what a record can hold. */
class GuestFormTest {
    private val local = GuestRecord.Local("Phone VM", "avf")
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
    fun theFormSaysWhatItLacks() {
        fun lacks(host: String = "desk.lan", port: String = "22", user: String = "me") = formLacks(desk, "", host, port, user)
        assertNull("the name can be left out", lacks())
        assertEquals("Fill in the address and the user.", lacks(host = "", user = " "))
        assertEquals("Fill in the address.", lacks(host = ""))
        assertEquals("Fill in the user.", lacks(user = ""))
        for (port in listOf("", "0", "65536")) assertTrue(port, "port" in lacks(port = port).orEmpty())
        assertTrue("a space", lacks(host = "desk lan") != null && lacks(user = "me you") != null)
        assertNull("a TCP agent has no user", formLacks(desk.copy(transport = GuestRecord.Transport.TCP), "", "desk.lan", "9100", ""))
        assertTrue("the VM's rename", "name" in formLacks(local, " ", "", "", "").orEmpty())
    }

    @Test
    fun onlyAChangedAddressIsLookedUpAmongTheOthers() {
        assertNull("a new name", newAddress(desk, remote(name = "Box", socket = "/s")))
        for (moved in listOf(remote(host = "box.lan"), remote(port = "2222"), remote(user = "you"))) assertEquals(moved, newAddress(desk, moved))
        assertNull("nothing to store", newAddress(desk, remote(host = "")))
        assertNull(newAddress(local, local.copy(name = "Pixel")))
        val blank = GuestStore.sshRecord("", 22, "")
        assertEquals("a machine to add", "desk.lan", newAddress(blank, editedGuest(blank, "", "desk.lan", "22", "me", ""))?.host)
    }

    @Test
    fun theLocalGuestOnlyTakesAName() {
        assertEquals(local.copy(name = "Pixel"), editedGuest(local, "Pixel", "", "", "", ""))
        assertNull(editedGuest(local, " ", "", "", "", ""))
    }
}
