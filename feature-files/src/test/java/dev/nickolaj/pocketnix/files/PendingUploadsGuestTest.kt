package dev.nickolaj.pocketnix.files

import dev.nickolaj.pocketnix.agent.FakeAgent
import dev.nickolaj.pocketnix.agent.GuestFiles
import dev.nickolaj.pocketnix.agent.Refusal
import dev.nickolaj.pocketnix.agent.TcpDialer
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.FakeContext
import dev.nickolaj.pocketnix.core.GuestRecord
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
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

    private val uploads = CopyOnWriteArrayList<String>()

    /** An agent that takes files but those [refuse] tells by their size, and has their contents in [uploads]. */
    private fun taking(refuse: (Int) -> Boolean = { false }) = FakeAgent(refuse = { Refusal("full", Wire.CODE_INVALID).takeIf { _ -> refuse(it.getInt("size")) } }) { c ->
        uploads += String(c.input.readNBytes(c.hello.getInt("size")))
        c.send(JSONObject().put("type", "done"))
    }

    private fun keep(context: FakeContext, path: String, vararg contents: String) = contents.forEach { PendingUploads.keep(context, desk, path, File(tmp.root, "copy-$it").apply { writeText(it) }) }

    @Test
    fun aRefusedFileIsKeptForTheNextTry() {
        val context = FakeContext(tmp.newFolder("files"))
        keep(context, "home/me/notes", "notes")
        keep(context, "home/me/draft", "a long draft")
        var full = true
        taking(refuse = { full && it > 5 }).use { agent ->
            val files = GuestFiles(agent.dialer, "test")
            assertEquals(setOf("home/me/notes"), PendingUploads.retry(context, desk, files))
            full = false
            assertEquals(setOf("home/me/draft"), PendingUploads.retry(context, desk, files))
        }
    }

    @Test
    fun onlyTheNewestSaveOfAFileGoesUp() {
        val files = tmp.newFolder("files")
        val context = FakeContext(files)
        keep(context, "home/me/notes", *Array(12) { "version $it" })
        // Made last, as a directory may list files by when they were made.
        for ((name, path, day) in listOf(Triple("c0de", "notes", 3L), Triple("beef", "draft", 2L), Triple("f00d", "draft", 1L))) {
            val kept = File(files, "guests/desk/pending-uploads/$name").apply { writeText("without a number, day $day") }
            File("$kept.path").apply { writeText("home/me/$path") }.setLastModified(day * 86_400_000)
        }
        taking().use { PendingUploads.retry(context, desk, GuestFiles(it.dialer, "test")) }
        assertEquals(setOf("version 11", "without a number, day 2"), uploads.toSet())
        assertEquals("nothing is left of the older ones", emptyList<File>(), File(files, "guests/desk/pending-uploads").listFiles().orEmpty().toList())
    }

    @Test
    fun aCopyTheMachineNeverTakesHoldsBackNoNewerOne() {
        val context = FakeContext(tmp.newFolder("files"))
        keep(context, "home/me/notes", "too long for its disk", "short")
        taking(refuse = { it > 10 }).use { assertEquals(setOf("home/me/notes"), PendingUploads.retry(context, desk, GuestFiles(it.dialer, "test"))) }
        assertEquals(listOf("short"), uploads)
    }

    /** What a death of the app between an upload and the end of its entry leaves. */
    @Test
    fun anEntryWithoutItsCopyIsDropped() {
        val files = tmp.newFolder("files")
        val context = FakeContext(files)
        val dir = File(files, "guests/desk/pending-uploads")
        keep(context, "home/me/notes", "saved")
        dir.listFiles().orEmpty().single { !it.name.endsWith(".path") }.delete()
        taking().use { agent ->
            val guest = GuestFiles(agent.dialer, "test")
            assertEquals(emptySet<String>(), PendingUploads.retry(context, desk, guest))
            assertEquals(emptyList<File>(), dir.listFiles().orEmpty().toList())
        }
        assertEquals(emptyList<String>(), uploads)
    }

    @Test
    fun aLaterSaveThatWorkedTakesThePlaceOfTheKeptOnes() {
        val context = FakeContext(tmp.newFolder("files"))
        keep(context, "home/me/notes", "old")
        keep(context, "home/me/other", "other")
        runCatching { PendingUploads.save(context, desk, "home/me/other") { throw IOException("away") } }
        PendingUploads.save(context, desk, "home/me/notes") {}
        taking().use { PendingUploads.retry(context, desk, GuestFiles(it.dialer, "test")) }
        assertEquals("a save that failed takes no place", listOf("other"), uploads)
    }

    @Test
    fun aSaveMadeWhileAnOlderOneGoesUpLandsLast() {
        val context = FakeContext(tmp.newFolder("files"))
        keep(context, "home/me/notes", "old")
        val saving = CountDownLatch(1)
        val agent = FakeAgent { c ->
            saving.countDown()
            // Time for the save below to overtake this one.
            Thread.sleep(OVERTAKE_MS)
            uploads += String(c.input.readNBytes(c.hello.getInt("size")))
            c.send(JSONObject().put("type", "done"))
        }
        agent.use {
            val retry = thread { PendingUploads.retry(context, desk, GuestFiles(it.dialer, "test")) }
            saving.await()
            PendingUploads.save(context, desk, "home/me/notes") { uploads += "new" }
            retry.join()
        }
        assertEquals(listOf("old", "new"), uploads)
    }

    @Test
    fun theLocalGuestsAreWhereTheyWere() {
        val files = tmp.newFolder("files")
        PendingUploads.keep(FakeContext(files), local, "home/me/notes", tmp.newFile("copy").apply { writeText("edited") })
        assertEquals(2, File(files, "pending-uploads").listFiles().orEmpty().size)
    }

    private companion object {
        const val OVERTAKE_MS = 200L
    }
}
