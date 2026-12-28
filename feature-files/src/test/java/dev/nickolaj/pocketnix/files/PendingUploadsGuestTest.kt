package dev.nickolaj.pocketnix.files

import dev.nickolaj.pocketnix.agent.FakeAgent
import dev.nickolaj.pocketnix.agent.GuestFiles
import dev.nickolaj.pocketnix.agent.Refusal
import dev.nickolaj.pocketnix.agent.TcpDialer
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.FakeContext
import dev.nickolaj.pocketnix.core.GuestRecord
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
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
        assertEquals(emptySet<String>(), PendingUploads.retry(context, local, GuestFiles(TcpDialer("127.0.0.1", 1), "test")))
        assertTrue(File(files, "guests/desk/pending-uploads").listFiles().orEmpty().size == 2)
    }

    @Test
    fun onlyAFileWithNothingLeftToSaveCountsAsSaved() {
        val context = FakeContext(tmp.newFolder("files"))
        for ((i, path) in listOf("home/me/notes", "home/me/draft", "home/me/draft").withIndex()) PendingUploads.keep(context, desk, path, tmp.newFile("copy$i").apply { writeText("edited") })
        val drafts = AtomicInteger()
        FakeAgent(refuse = { h -> Refusal("full", Wire.CODE_INVALID).takeIf { h.getString("path").endsWith("draft") && drafts.incrementAndGet() == 2 } }) { c ->
            c.input.readNBytes(c.hello.getInt("size"))
            c.send(JSONObject().put("type", "done"))
        }.use { agent ->
            val files = GuestFiles(agent.dialer, "test")
            assertEquals("a draft is still kept", setOf("home/me/notes"), PendingUploads.retry(context, desk, files))
            assertEquals(setOf("home/me/draft"), PendingUploads.retry(context, desk, files))
        }
    }

    @Test
    fun theLocalGuestsAreWhereTheyWere() {
        val files = tmp.newFolder("files")
        PendingUploads.keep(FakeContext(files), local, "home/me/notes", tmp.newFile("copy").apply { writeText("edited") })
        assertEquals(2, File(files, "pending-uploads").listFiles().orEmpty().size)
    }
}
