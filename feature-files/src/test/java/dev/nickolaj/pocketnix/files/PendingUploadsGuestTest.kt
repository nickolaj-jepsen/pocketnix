package dev.nickolaj.pocketnix.files

import dev.nickolaj.pocketnix.agent.GuestFiles
import dev.nickolaj.pocketnix.agent.TcpDialer
import dev.nickolaj.pocketnix.core.FakeContext
import dev.nickolaj.pocketnix.core.GuestRecord
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A save kept while a guest was away waits for that guest, and no other. */
class PendingUploadsGuestTest {
    @get:Rule val tmp = TemporaryFolder()

    private val local = GuestRecord.Local("This phone", "avf")
    private val desk = GuestRecord.Remote("desk", "Desk", GuestRecord.Transport.TCP, "h", 1, "", "", null)

    @Test
    fun aKeptSaveLivesUnderItsGuest() {
        val files = tmp.newFolder("files")
        val context = FakeContext(files)
        val copy = tmp.newFile("copy").apply { writeText("edited") }

        PendingUploads.keep(context, desk, "home/me/notes", copy)

        assertEquals(setOf("edited", "home/me/notes"), File(files, "guests/desk/pending-uploads").listFiles().orEmpty().map { it.readText() }.toSet())
        assertFalse(copy.exists())
        // A dial nobody answers: the local guest has nothing to send, so it never tries.
        assertEquals(0, PendingUploads.retry(context, local, GuestFiles(TcpDialer("127.0.0.1", 1), "test")))
        assertTrue(File(files, "guests/desk/pending-uploads").listFiles().orEmpty().size == 2)
    }

    @Test
    fun theLocalGuestsAreWhereTheyWere() {
        val files = tmp.newFolder("files")
        PendingUploads.keep(FakeContext(files), local, "home/me/notes", tmp.newFile("copy").apply { writeText("edited") })
        assertEquals(2, File(files, "pending-uploads").listFiles().orEmpty().size)
    }
}
