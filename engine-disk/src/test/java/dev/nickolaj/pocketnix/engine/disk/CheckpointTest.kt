package dev.nickolaj.pocketnix.engine.disk

import dev.nickolaj.pocketnix.core.FakeContext
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** [Checkpoint] on real files, with the process killed, the power cut or a file operation failing at each of its steps. */
class CheckpointTest {
    private val root = Files.createTempDirectory("checkpoint").toFile()
    private var phones = 0

    @After
    fun cleanUp() {
        root.deleteRecursively()
    }

    /** A files directory with a disk of [OLD] whose agent has the balloon. */
    private inner class Phone {
        val dir = File(root, "${phones++}").apply { mkdir() }
        private val deleted = File(root, "${dir.name}-deleted").apply { mkdir() }
        val disk = File(dir, "disk.img").apply { writeBytes(OLD) }
        val balloon = File(dir, "disk.balloon").apply { writeText("the mark") }
        val copy = File(dir, "disk.checkpoint")
        val note = File(dir, "disk.checkpoint.json")
        val fs = NioFs(dir, deleted)

        /** What the managed store was given back, in order. */
        val restored = mutableListOf<String>()

        val names: Set<String> get() = dir.list()!!.toSet()

        fun checkpoint(fs: DiskFs = this.fs) = Checkpoint(dir, fs, syncStep = MIB.toLong())

        fun restore(choices: JSONObject) {
            assertEquals("a power cut can't take back the disk these choices go with", 0, fs.unsyncedNames)
            restored += choices.getString("user")
        }

        fun take(c: Checkpoint = checkpoint(), stop: () -> Boolean = { false }) = c.take(CHOICES, RESERVE, stop) { _, _ -> }

        /** The guest goes on after a checkpoint. */
        fun takeThenChange() = apply {
            assertTrue(take())
            RandomAccessFile(disk, "rw").use {
                it.setLength(0)
                it.write(NEW)
            }
        }

        /** Its files are MiBs, and the tests that stop at every step use hundreds of phones. */
        fun delete() {
            dir.deleteRecursively()
            deleted.deleteRecursively()
        }

        /** What an app start does. */
        fun nextStart() {
            checkpoint().reconcile(::restore)
            checkpoint().sweepPart()
        }
    }

    // What holds after an operation that was cut short, and what the next start makes of it.

    private fun checkMaking(phone: Phone, step: String, inode: Any) {
        assertArrayEquals("$step: the disk", OLD, phone.disk.readBytes())
        assertEquals("$step: the same file", inode, phone.disk.inode)
        if (phone.copy.exists()) assertArrayEquals("$step: a copy with the name is whole", OLD, phone.copy.readBytes())
        if (phone.note.exists()) assertTrue("$step: no note outlives its file", phone.copy.exists() || File(phone.dir, "disk.checkpoint.part").exists())
        phone.nextStart()
        assertEquals("$step: no choices go back", emptyList<String>(), phone.restored)
        assertEquals("$step: the mark", "the mark", phone.balloon.readText())
        if (!phone.copy.exists()) {
            assertEquals("$step: nothing is left", setOf("disk.img", "disk.balloon"), phone.names)
            assertTrue("$step: it can be made again", phone.take())
        }
        assertEquals("$step: only whole files", setOf("disk.img", "disk.balloon", "disk.checkpoint", "disk.checkpoint.json"), phone.names)
        assertArrayEquals("$step: the disk after the next start", OLD, phone.disk.readBytes())
        phone.disk.writeBytes(NEW)
        checkGoingBack(phone, step)
    }

    private fun checkDiscard(phone: Phone, step: String) {
        if (phone.copy.exists()) {
            assertArrayEquals("$step: the disk stays until the copy takes its place", NEW, phone.disk.readBytes())
            assertArrayEquals("$step: the copy", OLD, phone.copy.readBytes())
            assertEquals("$step: no choices without their disk", emptyList<String>(), phone.restored)
        } else {
            assertArrayEquals("$step: the old disk", OLD, phone.disk.readBytes())
            assertFalse("$step: no mark vouches for it", phone.balloon.exists())
        }
        phone.nextStart()
        if (phone.copy.exists()) {
            assertArrayEquals("$step: the disk after the next start", NEW, phone.disk.readBytes())
            checkGoingBack(phone, step)
        } else {
            assertArrayEquals("$step: the old disk after the next start", OLD, phone.disk.readBytes())
            assertEquals("$step: the old choices", setOf("alice"), phone.restored.toSet())
            assertEquals("$step: nothing is left", setOf("disk.img"), phone.names)
        }
    }

    private fun checkKeep(phone: Phone, step: String) {
        assertArrayEquals("$step: the disk", NEW, phone.disk.readBytes())
        if (phone.copy.exists()) assertArrayEquals("$step: the copy", OLD, phone.copy.readBytes())
        if (phone.note.exists()) assertTrue("$step: no note outlives its file", phone.copy.exists())
        phone.nextStart()
        assertArrayEquals("$step: the disk after the next start", NEW, phone.disk.readBytes())
        assertEquals("$step: the choices stay", emptyList<String>(), phone.restored)
        if (phone.copy.exists()) {
            phone.checkpoint().discard(phone::restore)
            assertArrayEquals("$step: it can still go back", OLD, phone.disk.readBytes())
            assertEquals("$step: and a power cut can't undo that", 0, phone.fs.unsyncedNames)
        } else {
            assertEquals("$step: nothing is left", setOf("disk.img", "disk.balloon"), phone.names)
        }
    }

    private fun checkGoingBack(phone: Phone, step: String) {
        phone.checkpoint().discard(phone::restore)
        assertArrayEquals("$step: going back", OLD, phone.disk.readBytes())
        assertEquals("$step: going back's choices", listOf("alice"), phone.restored)
        assertEquals("$step: going back leaves nothing", setOf("disk.img"), phone.names)
    }

    /**
     * Has [operation] killed in its first call of [DiskFs], then, on another phone, in its second, until one gets through,
     * with [check] after each. Returns the calls it was killed in.
     */
    private fun killAtEveryStep(setUp: (Phone) -> Unit, operation: (Phone, Checkpoint) -> Unit, check: (Phone, String) -> Unit): Set<String> {
        val killedIn = LinkedHashSet<String>()
        var n = 1
        while (true) {
            val phone = Phone().also(setUp)
            val dying = FaultyFs(phone.fs, n, lasting = true) { Killed() }
            val done = runCatching { operation(phone, phone.checkpoint(dying)) }
            val call = dying.hit
            if (call == null) {
                done.getOrThrow()
                check(phone, "got through")
                phone.delete()
                return killedIn
            }
            assertTrue("$call threw ${done.exceptionOrNull()}", done.exceptionOrNull() is Killed)
            check(phone, "killed in call $n, $call")
            phone.delete()
            killedIn += call
            n++
        }
    }

    /** As [killAtEveryStep], with the power gone: each time with none, some and all of the directory's latest changes lost. */
    private fun cutThePowerAtEveryStep(setUp: (Phone) -> Unit, operation: (Phone, Checkpoint) -> Unit, check: (Phone, String, done: Boolean) -> Unit) {
        var n = 1
        while (true) {
            var call: String? = null
            var lost = 0
            do {
                val phone = Phone().also(setUp)
                assertEquals("the operation starts from names that stay", 0, phone.fs.unsyncedNames)
                val dying = FaultyFs(phone.fs, n, lasting = true) { Killed() }
                runCatching { operation(phone, phone.checkpoint(dying)) }
                call = dying.hit
                val changes = phone.fs.unsyncedNames
                phone.fs.losePower(lost)
                check(phone, "power cut in call $n, $call, which loses $lost of $changes changes", call == null)
                phone.delete()
            } while (lost++ < changes)
            if (call == null) return
            n++
        }
    }

    /** As [killAtEveryStep], with a call that fails and a process that lives on. */
    private fun failAtEveryStep(setUp: (Phone) -> Unit, operation: (Phone, Checkpoint) -> Unit, check: (Phone, String) -> Unit) {
        var n = 1
        while (true) {
            val phone = Phone().also(setUp)
            val failing = FaultyFs(phone.fs, n, lasting = false) { IOException("no") }
            val done = runCatching { operation(phone, phone.checkpoint(failing)) }
            val call = failing.hit ?: return
            assertEquals("$call's failure is reported", "no", done.exceptionOrNull()?.message)
            check(phone, "failed in call $n, $call")
            phone.delete()
            n++
        }
    }

    @Test
    fun aKillAtAnyStepOfMakingLeavesTheDiskAndNoHalfCheckpoint() {
        lateinit var inode: Any
        killAtEveryStep({ inode = it.disk.inode }, { phone, c -> phone.take(c) }) { phone, step -> checkMaking(phone, step, inode) }
    }

    @Test
    fun aKillAtAnyStepOfDiscardLeavesOneWholeDisk() {
        killAtEveryStep({ it.takeThenChange() }, { phone, c -> c.discard(phone::restore) }, ::checkDiscard)
    }

    @Test
    fun aKillAtAnyStepOfKeepLeavesTheDisk() {
        killAtEveryStep({ it.takeThenChange() }, { _, c -> c.keep() }, ::checkKeep)
    }

    @Test
    fun theKillsCoverEveryCall() {
        val killedIn = killAtEveryStep({}, { phone, c -> phone.take(c) }) { _, _ -> } +
            killAtEveryStep({ it.takeThenChange() }, { phone, c -> c.discard(phone::restore) }) { _, _ -> } +
            killAtEveryStep({ it.takeThenChange() }, { _, c -> c.keep() }) { _, _ -> }
        assertEquals(DiskFs::class.java.methods.map { it.name }.toSet(), killedIn)
    }

    @Test
    fun aKillWhileAStartClearsUpIsMadeGoodByTheNext() {
        // Each operation, killed at each step, then the start after it killed at each of its own.
        fun twice(setUp: (Phone) -> Unit, operation: (Phone, Checkpoint) -> Unit, check: (Phone, String) -> Unit) {
            var n = 1
            do {
                var got: String? = null
                killAtEveryStep(
                    { phone ->
                        setUp(phone)
                        val dying = FaultyFs(phone.fs, n, lasting = true) { Killed() }
                        runCatching { operation(phone, phone.checkpoint(dying)) }
                        got = dying.hit
                    },
                    { phone, c ->
                        c.reconcile(phone::restore)
                        c.sweepPart()
                    }
                ) { phone, step -> check(phone, "killed in call $n, $got, then at the next start $step") }
                n++
            } while (got != null)
        }
        lateinit var inode: Any
        twice({ inode = it.disk.inode }, { phone, c -> phone.take(c) }) { phone, step -> checkMaking(phone, step, inode) }
        twice({ it.takeThenChange() }, { phone, c -> c.discard(phone::restore) }, ::checkDiscard)
        twice({ it.takeThenChange() }, { _, c -> c.keep() }, ::checkKeep)
    }

    @Test
    fun aPowerCutAtAnyStepLeavesWholeFiles() {
        lateinit var inode: Any
        cutThePowerAtEveryStep({ inode = it.disk.inode }, { phone, c -> phone.take(c) }) { phone, step, done ->
            if (done) assertTrue("$step: a checkpoint that was reported stays", phone.copy.exists())
            if (phone.copy.exists()) assertTrue("$step: with its note", phone.note.exists())
            checkMaking(phone, step, inode)
        }
        cutThePowerAtEveryStep({ it.takeThenChange() }, { phone, c -> c.discard(phone::restore) }) { phone, step, done ->
            if (done) assertEquals("$step: a discard that was reported is over", setOf("disk.img"), phone.names)
            checkDiscard(phone, step)
        }
        cutThePowerAtEveryStep({ it.takeThenChange() }, { _, c -> c.keep() }) { phone, step, done ->
            if (done) assertFalse("$step: a deletion that was reported holds", phone.copy.exists())
            checkKeep(phone, step)
        }
    }

    @Test
    fun theNotesNameIsDurableBeforeItsCheckpointHasOne() {
        val phone = Phone()
        val watched = FaultyFs(phone.fs, at = 0, lasting = false) { Killed() }
        assertTrue(phone.take(phone.checkpoint(watched)))
        assertEquals(listOf("rename", "syncDir", "rename", "syncDir"), watched.calls.filter { it == "rename" || it == "syncDir" })
    }

    @Test
    fun aFailureAtAnyStepLeavesWholeFiles() {
        val before = setOf("disk.img", "disk.balloon")
        lateinit var inode: Any
        failAtEveryStep({ inode = it.disk.inode }, { phone, c -> phone.take(c) }) { phone, step ->
            assertTrue("$step: ${phone.names}", phone.names == before || phone.names == before + setOf("disk.checkpoint", "disk.checkpoint.json"))
            checkMaking(phone, step, inode)
        }
        failAtEveryStep({ it.takeThenChange() }, { phone, c -> c.discard(phone::restore) }, ::checkDiscard)
        failAtEveryStep({ it.takeThenChange() }, { _, c -> c.keep() }, ::checkKeep)
    }

    @Test
    fun aDiscardCutShortRestoresTheManagedChoicesAtTheNextStart() {
        val phone = Phone().takeThenChange()
        assertThrows(Killed::class.java) { phone.checkpoint().discard { throw Killed() } }
        assertArrayEquals(OLD, phone.disk.readBytes())
        // A start whose restore fails leaves it to the one after.
        assertThrows(IOException::class.java) { phone.checkpoint().reconcile { throw IOException("full") } }
        phone.nextStart()
        phone.nextStart()
        assertEquals("once", listOf("alice"), phone.restored)
    }

    @Test
    fun noCheckpointIsMadeWhileADiscardIsUnfinished() {
        val phone = Phone().takeThenChange()
        assertThrows(IOException::class.java) { phone.checkpoint().discard { throw IOException("full") } }
        assertThrows(IOException::class.java) { phone.take() }
        assertFalse(phone.copy.exists())
        phone.nextStart()
        assertEquals("the choices weren't lost", listOf("alice"), phone.restored)
        assertTrue("and then it can be made", phone.take())
    }

    @Test
    fun aNoteOfAnotherFileRestoresNothing() {
        fun foreign(phone: Phone) = phone.note.writeText("""{"inode": 1, "managed": {"user": "mallory"}}""")

        val noCheckpoint = Phone().also(::foreign)
        noCheckpoint.nextStart()
        assertEquals(emptyList<String>(), noCheckpoint.restored)
        assertFalse(noCheckpoint.note.exists())

        val discarded = Phone().takeThenChange().also(::foreign)
        discarded.checkpoint().discard(discarded::restore)
        assertArrayEquals(OLD, discarded.disk.readBytes())
        assertEquals(emptyList<String>(), discarded.restored)

        val started = Phone().takeThenChange().also(::foreign)
        started.nextStart()
        assertFalse(started.note.exists())
        assertArrayEquals("the checkpoint stays", OLD, started.copy.readBytes())
    }

    @Test
    fun aNoteThatMakesNoSenseRestoresNothing() {
        val phone = Phone().takeThenChange().apply { note.writeText("{\"ino") }
        phone.checkpoint().discard(phone::restore)
        assertArrayEquals(OLD, phone.disk.readBytes())
        assertEquals(emptyList<String>(), phone.restored)
        assertEquals(setOf("disk.img"), phone.names)
    }

    @Test
    fun anUnmanagedGuestsDiscardRestoresNothing() {
        val phone = Phone()
        phone.checkpoint().take(null, RESERVE, { false }) { _, _ -> }
        phone.checkpoint().discard(phone::restore)
        assertEquals(emptyList<String>(), phone.restored)
        assertEquals(setOf("disk.img"), phone.names)
    }

    @Test
    fun theCopyReadsOnlyDataRanges() {
        val phone = Phone()
        // Two ranges, the first longer than a buffer and off its boundaries; what's outside them mustn't show.
        phone.disk.writeBytes(ByteArray(3 * MIB) { 'x'.code.toByte() })
        phone.fs.data = listOf(5L until MIB + 10L, 2L * MIB until 2L * MIB + 3)
        assertTrue(phone.take())
        val want = ByteArray(3 * MIB)
        want.fill('x'.code.toByte(), 5, MIB + 10)
        want.fill('x'.code.toByte(), 2 * MIB, 2 * MIB + 3)
        assertArrayEquals(want, phone.copy.readBytes())
    }

    @Test
    fun dataOnlyInThePageCacheIsCopied() {
        val phone = Phone()
        phone.fs.holesUntilSynced = true
        assertTrue(phone.take())
        assertArrayEquals(OLD, phone.copy.readBytes())
    }

    @Test
    fun aRunOfZerosStaysAHole() {
        val phone = Phone()
        assertTrue(phone.take())
        assertArrayEquals(OLD, phone.copy.readBytes())
        val zeros = MIB until 2 * MIB
        assertTrue("${phone.fs.writes}", phone.fs.writes.isNotEmpty() && phone.fs.writes.none { it.first <= zeros.last && it.last >= zeros.first })
    }

    @Test
    fun theCopyIsAsLongAsTheDisk() {
        val phone = Phone()
        RandomAccessFile(phone.disk, "rw").use { it.setLength(7L * MIB) }
        phone.fs.data = listOf(0L until OLD.size)
        assertTrue(phone.take())
        assertEquals(7L * MIB, phone.copy.length())
        assertEquals("a hole behind the data", phone.fs.writes.last().last, OLD.size - 1L)
    }

    @Test
    fun theCopyIsWrittenBackAsItGoes() {
        val phone = Phone()
        phone.disk.writeBytes(ByteArray(5 * MIB) { 1 })
        assertTrue(phone.take())
        assertEquals("no more than a step waits", MIB.toLong(), phone.fs.mostUnsynced)
    }

    @Test
    fun theProgressIsOfWhatTheDiskTakes() {
        val phone = Phone()
        phone.fs.allocates = 2L * MIB
        val seen = mutableListOf<Pair<Long, Long>>()
        assertTrue(phone.checkpoint().take(null, RESERVE, { false }) { done, total -> seen += done to total })
        assertEquals(listOf(1L * MIB to 2L * MIB, 2L * MIB to 2L * MIB, 2L * MIB to 2L * MIB), seen)
    }

    @Test
    fun noRoomIsRefusedBeforeAnythingIsWritten() {
        val phone = Phone()
        phone.fs.allocates = 10 * GIB
        // The copy, the phone's reserve, and 2 GiB for the guest to go on in.
        assertEquals(13 * GIB, phone.checkpoint().needed(reserve = GIB))
        phone.fs.free = 13 * GIB - 1
        val refused = FaultyFs(phone.fs, at = 0, lasting = false) { Killed() }
        assertThrows(IOException::class.java) { phone.checkpoint(refused).take(null, GIB, { false }) { _, _ -> } }
        assertFalse("${refused.calls}", "create" in refused.calls || "write" in refused.calls)
        phone.fs.free = 13 * GIB
        assertTrue(phone.checkpoint().take(null, GIB, { false }) { _, _ -> })
    }

    @Test
    fun spaceRunningOutMidCopyDeletesThePart() {
        val phone = Phone()
        phone.fs.onWrite = { phone.fs.free = RESERVE - 1 }
        assertThrows(IOException::class.java) { phone.take() }
        assertEquals("it stopped at the first look", 1, phone.fs.writes.size)
        assertEquals(setOf("disk.img", "disk.balloon"), phone.names)
        assertArrayEquals(OLD, phone.disk.readBytes())
    }

    @Test
    fun aCancelDeletesThePart() {
        val phone = Phone()
        assertFalse(phone.take(stop = { phone.fs.writes.isNotEmpty() }))
        assertEquals(1, phone.fs.writes.size)
        assertEquals(setOf("disk.img", "disk.balloon"), phone.names)
        // After the last byte, before the copy has its name.
        var read = 0L
        assertFalse(phone.checkpoint().take(null, RESERVE, { read == OLD.size.toLong() }) { done, _ -> read = done })
        assertEquals(setOf("disk.img", "disk.balloon"), phone.names)
    }

    @Test
    fun aDiskWrittenDuringTheCopyMakesNoCheckpoint() {
        val phone = Phone()
        Files.setLastModifiedTime(phone.disk.toPath(), FileTime.fromMillis(1_000_000))
        phone.fs.onWrite = { phone.disk.appendBytes(byteArrayOf(1)) }
        assertThrows(IOException::class.java) { phone.take() }
        assertEquals(setOf("disk.img", "disk.balloon"), phone.names)

        val cut = Phone()
        cut.fs.onWrite = { RandomAccessFile(cut.disk, "rw").use { it.setLength(1) } }
        assertThrows(IOException::class.java) { cut.take() }
        assertEquals(setOf("disk.img", "disk.balloon"), cut.names)
    }

    @Test
    fun aDiscardDropsTheBalloonMark() {
        val phone = Phone().takeThenChange()
        phone.checkpoint().discard(phone::restore)
        assertFalse(phone.balloon.exists())
    }

    @Test
    fun makingLeavesTheBalloonMark() {
        val phone = Phone()
        val inode = phone.disk.inode
        assertTrue(phone.take())
        assertEquals("the mark", phone.balloon.readText())
        assertEquals("the file it's of", inode, phone.disk.inode)
        assertNotEquals(inode, phone.copy.inode)
    }

    @Test
    fun aSecondCheckpointIsRefused() {
        val phone = Phone().takeThenChange()
        val note = phone.note.readText()
        assertThrows(IOException::class.java) { phone.take() }
        assertArrayEquals(OLD, phone.copy.readBytes())
        assertEquals(note, phone.note.readText())
    }

    @Test
    fun nothingIsDoneWithoutACheckpoint() {
        val phone = Phone()
        assertNull(phone.checkpoint().taken())
        assertThrows(IOException::class.java) { phone.checkpoint().discard(phone::restore) }
        assertThrows(IOException::class.java) { phone.checkpoint().keep() }
        assertEquals(setOf("disk.img", "disk.balloon"), phone.names)
        assertArrayEquals(OLD, phone.disk.readBytes())
    }

    @Test
    fun aMissingDiskComesBackFromItsCheckpoint() {
        val phone = Phone().takeThenChange()
        assertTrue(phone.disk.delete())
        phone.nextStart()
        phone.checkpoint().discard(phone::restore)
        assertArrayEquals(OLD, phone.disk.readBytes())
        assertThrows("nothing to copy", IOException::class.java) { Phone().apply { disk.delete() }.take() }
    }

    @Test
    fun theCheckpointSaysWhenItWasMadeAndWhatItTakes() {
        val phone = Phone().takeThenChange()
        Files.setLastModifiedTime(phone.copy.toPath(), FileTime.fromMillis(1_750_000_000_123))
        phone.fs.allocates = 4096
        assertEquals(Checkpoint.Taken(at = 1_750_000_000_123, allocated = 4096), phone.checkpoint().taken())
    }

    @Test
    fun theSweepOfOldPartsLeavesACheckpoint() {
        val phone = Phone().takeThenChange()
        val part = File(phone.dir, "disk.img.part").apply { writeText("half") }
        for (f in listOf(part, phone.copy)) assertTrue(f.setLastModified(1_000_000))
        DiskImage.sweepParts(FakeContext(phone.dir))
        assertFalse(part.exists())
        assertArrayEquals(OLD, phone.copy.readBytes())
    }

    /** The process is gone: no failure, so nothing that handles one may take it for that. */
    private class Killed : Error("killed")

    /** [fs], whose [at]th call throws [fault] instead, a write after half of it. With [lasting], every later call does too. */
    private class FaultyFs(private val fs: DiskFs, private val at: Int, private val lasting: Boolean, private val fault: () -> Throwable) : DiskFs {
        val calls = mutableListOf<String>()

        /** The call that was first to throw, null while none was. */
        var hit: String? = null
            private set

        private fun <T> call(name: String, half: () -> Unit = {}, real: () -> T): T {
            calls += name
            if (calls.size == at) {
                hit = name
                half()
                throw fault()
            }
            if (lasting && hit != null) throw fault()
            return real()
        }

        override fun inode(file: File) = call("inode") { fs.inode(file) }
        override fun modified(file: File) = call("modified") { fs.modified(file) }
        override fun allocated(file: File) = call("allocated") { fs.allocated(file) }
        override fun free() = call("free") { fs.free() }
        override fun dataRange(fd: FileDescriptor, from: Long) = call("dataRange") { fs.dataRange(fd, from) }
        override fun create(file: File) = call("create") { fs.create(file) }
        override fun write(to: RandomAccessFile, at: Long, bytes: ByteArray, count: Int) = call("write", half = { fs.write(to, at, bytes, count / 2) }) { fs.write(to, at, bytes, count) }
        override fun setLength(to: RandomAccessFile, length: Long) = call("setLength") { fs.setLength(to, length) }
        override fun sync(fd: FileDescriptor) = call("sync") { fs.sync(fd) }
        override fun syncDir() = call("syncDir") { fs.syncDir() }
        override fun rename(from: File, to: File) = call("rename") { fs.rename(from, to) }
        override fun delete(file: File) = call("delete") { fs.delete(file) }
    }

    /**
     * The real files of [dir], with the disk's data, its size and the phone's space as told. It knows what isn't durable yet:
     * what a file got since its last sync, and the directory's changes since its own, which a file system writes in order.
     * Deleted files live on in [deleted], as a power cut may bring them back.
     */
    private class NioFs(private val dir: File, private val deleted: File) : DiskFs {
        var free = 100 * GIB

        /** Null: all of the file. */
        var data: List<LongRange>? = null

        /** Null: the file's length. */
        var allocates: Long? = null

        /** Whether a file is all holes until it's synced. */
        var holesUntilSynced = false
        var onWrite: () -> Unit = {}

        /** The data written to the copies, not the notes. */
        val writes = mutableListOf<LongRange>()
        var mostUnsynced = 0L
            private set

        private class Open(val inode: Any, val file: RandomAccessFile) {
            var synced = 0L
            var unsynced = 0L
        }

        private val created = mutableListOf<Open>()
        private val synced = mutableSetOf<FileDescriptor>()
        private val undo = ArrayDeque<() -> Unit>()
        private var buried = 0
        val unsyncedNames: Int get() = undo.size

        /** Leaves [dir] as a power cut would that loses the last [lost] changes of names, and all content without a sync. */
        fun losePower(lost: Int) {
            repeat(lost) { undo.removeLast()() }
            undo.clear()
            for (f in dir.listFiles()!!) {
                val inode = f.inode
                val open = created.lastOrNull { it.inode == inode } ?: continue
                RandomAccessFile(f, "rw").use { if (it.length() > open.synced || open.unsynced > 0) it.setLength(open.synced) }
            }
        }

        override fun inode(file: File): Long? = if (file.exists()) file.inode as Long else null

        override fun modified(file: File): Long? = if (file.exists()) Files.getLastModifiedTime(file.toPath()).to(TimeUnit.NANOSECONDS) else null

        override fun allocated(file: File): Long? = if (file.exists()) allocates ?: file.length() else null

        override fun free() = free

        override fun dataRange(fd: FileDescriptor, from: Long): LongRange? {
            if (holesUntilSynced && fd !in synced) return null
            val all = data ?: listOf(0L until File(dir, "disk.img").length())
            return all.firstOrNull { it.last >= from }?.let { maxOf(it.first, from)..it.last }
        }

        override fun create(file: File): RandomAccessFile {
            val new = !file.exists()
            val open = RandomAccessFile(file, "rw").apply { setLength(0) }
            created += Open(file.inode, open)
            if (new) undo += { Files.delete(file.toPath()) }
            return open
        }

        private fun open(fd: FileDescriptor) = created.firstOrNull { it.file.fd === fd }

        override fun write(to: RandomAccessFile, at: Long, bytes: ByteArray, count: Int) {
            to.seek(at)
            to.write(bytes, 0, count)
            open(to.fd)!!.let {
                it.unsynced += count
                mostUnsynced = maxOf(mostUnsynced, it.unsynced)
            }
            if (!File(dir, "disk.checkpoint.json.tmp").exists()) {
                writes += at until at + count
                onWrite()
            }
        }

        override fun setLength(to: RandomAccessFile, length: Long) = to.setLength(length)

        override fun sync(fd: FileDescriptor) {
            synced += fd
            open(fd)?.let {
                it.synced = it.file.length()
                it.unsynced = 0
            }
        }

        override fun syncDir() = undo.clear()

        override fun rename(from: File, to: File) {
            val replaced = if (to.exists()) bury(to) else null
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE)
            undo += {
                Files.move(to.toPath(), from.toPath())
                if (replaced != null) Files.move(replaced.toPath(), to.toPath())
            }
        }

        override fun delete(file: File) {
            if (!file.exists()) return
            val buried = bury(file)
            Files.delete(file.toPath())
            undo += { Files.move(buried.toPath(), file.toPath()) }
        }

        /** Another name for [file], so that it keeps its inode. */
        private fun bury(file: File): File = File(deleted, "${buried++}").also { Files.createLink(it.toPath(), file.toPath()) }
    }

    private companion object {
        const val MIB = 1 shl 20
        const val GIB = 1L shl 30
        const val RESERVE = GIB
        val CHOICES: JSONObject = JSONObject("""{"user": "alice"}""")

        /** The disk when the checkpoint is made: data, a MiB of zeros, and an end off every boundary. */
        val OLD = ByteArray(MIB) { 'o'.code.toByte() } + ByteArray(MIB) + ByteArray(1000) { 'd'.code.toByte() }

        /** The disk after the guest went on. */
        val NEW = ByteArray(MIB / 2) { 'n'.code.toByte() } + ByteArray(2 * MIB) { 'w'.code.toByte() }

        val File.inode: Any get() = Files.getAttribute(toPath(), "unix:ino")
    }
}
