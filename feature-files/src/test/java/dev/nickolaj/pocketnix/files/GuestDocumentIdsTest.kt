package dev.nickolaj.pocketnix.files

import dev.nickolaj.pocketnix.core.GuestRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What keeps a kept document grant on its own guest. */
class GuestDocumentIdsTest {
    @Test
    fun theLocalGuestsIdsAreThePathsTheyWere() {
        assertEquals("/home/me/notes", GuestDocumentsProvider.docId(GuestRecord.LOCAL_ID, "home/me/notes"))
        assertEquals("/", GuestDocumentsProvider.docId(GuestRecord.LOCAL_ID, ""))
        assertEquals(GuestRecord.LOCAL_ID to "home/me/notes", GuestDocumentsProvider.splitDocId("/home/me/notes"))
    }

    @Test
    fun aRemotesIdsNameIt() {
        val id = GuestDocumentsProvider.docId("desk", "home/me/notes")
        assertEquals("desk" to "home/me/notes", GuestDocumentsProvider.splitDocId(id))
        assertEquals("desk" to "", GuestDocumentsProvider.splitDocId(GuestDocumentsProvider.docId("desk", "")))
        assertNull(GuestDocumentsProvider.splitDocId("home/me/notes"))
    }

    @Test
    fun aParentStaysInItsGuest() {
        assertEquals("/home", GuestDocumentsProvider.parentOf("/home/me"))
        assertEquals("/", GuestDocumentsProvider.parentOf("/home"))
        assertEquals("@desk/home", GuestDocumentsProvider.parentOf("@desk/home/me"))
        assertEquals("@desk/", GuestDocumentsProvider.parentOf("@desk/home"))
    }

    @Test
    fun aChildIsBelowItsParentInOneGuest() {
        assertTrue(GuestDocumentsProvider.documentIsChild("/", "/home/me"))
        assertTrue(GuestDocumentsProvider.documentIsChild("/home", "/home/me"))
        assertFalse(GuestDocumentsProvider.documentIsChild("/home", "/homer"))
        assertTrue(GuestDocumentsProvider.documentIsChild("@desk/", "@desk/home"))
        assertFalse("another guest's root", GuestDocumentsProvider.documentIsChild("/", "@desk/home"))
        assertFalse(GuestDocumentsProvider.documentIsChild("@desk/", "/home"))
    }
}
