package dev.nickolaj.pocketnix.files

import dev.nickolaj.pocketnix.agent.FakeAgent
import dev.nickolaj.pocketnix.agent.GuestFiles
import dev.nickolaj.pocketnix.agent.Refusal
import dev.nickolaj.pocketnix.agent.TcpDialer
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.FakeContext
import dev.nickolaj.pocketnix.core.GuestRecord
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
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

    private val uploads = CopyOnWriteArrayList<String>()

    /** An agent that takes files, but for the uploads [refuse] counts, and has their contents in [uploads]. */
    private fun taking(refuse: (Int) -> Boolean = { false }): FakeAgent {
        val asked = AtomicInteger()
        return FakeAgent(refuse = { Refusal("full", Wire.CODE_INVALID).takeIf { refuse(asked.incrementAndGet()) } }) { c ->
            uploads += String(c.input.readNBytes(c.hello.getInt("size")))
            c.send(JSONObject().put("type", "done"))
        }
    }

    private fun keep(context: FakeContext, path: String, vararg contents: String) = contents.forEach { PendingUploads.keep(context, desk, path, File(tmp.root, "copy-$it").apply { writeText(it) }) }

    @Test
    fun aFilesSavesGoUpInTheOrderTheyWereMade() {
        val files = tmp.newFolder("files")
        val context = FakeContext(files)
        val versions = List(12) { "version $it" }
        keep(context, "home/me/notes", *versions.toTypedArray())
        // Made last, as a directory may list files by when they were made.
        for ((name, day) in listOf("c0de" to 2L, "beef" to 1L)) {
            val kept = File(files, "guests/desk/pending-uploads/$name").apply { writeText("without a number, day $day") }
            File("$kept.path").apply { writeText("home/me/notes") }.setLastModified(day * 86_400_000)
        }
        taking().use { PendingUploads.retry(context, desk, GuestFiles(it.dialer, "test")) }
        assertEquals(listOf("without a number, day 1", "without a number, day 2") + versions, uploads)
    }

    /** The first is refused: were the second to go up, the next try would put the first over it. */
    @Test
    fun aRefusedSaveHoldsBackTheNewerOnesOfItsFile() {
        val context = FakeContext(tmp.newFolder("files"))
        keep(context, "home/me/notes", "old", "new")
        taking(refuse = { it == 1 }).use { agent ->
            val files = GuestFiles(agent.dialer, "test")
            assertEquals(emptySet<String>(), PendingUploads.retry(context, desk, files))
            assertEquals(setOf("home/me/notes"), PendingUploads.retry(context, desk, files))
        }
        assertEquals(listOf("old", "new"), uploads)
    }

    @Test
    fun aLaterSaveThatWorkedTakesThePlaceOfTheKeptOnes() {
        val context = FakeContext(tmp.newFolder("files"))
        keep(context, "home/me/notes", "old")
        keep(context, "home/me/other", "other")
        PendingUploads.saved(context, desk, "home/me/notes")
        taking().use { PendingUploads.retry(context, desk, GuestFiles(it.dialer, "test")) }
        assertEquals(listOf("other"), uploads)
    }

    @Test
    fun theLocalGuestsAreWhereTheyWere() {
        val files = tmp.newFolder("files")
        PendingUploads.keep(FakeContext(files), local, "home/me/notes", tmp.newFile("copy").apply { writeText("edited") })
        assertEquals(2, File(files, "pending-uploads").listFiles().orEmpty().size)
    }
}
