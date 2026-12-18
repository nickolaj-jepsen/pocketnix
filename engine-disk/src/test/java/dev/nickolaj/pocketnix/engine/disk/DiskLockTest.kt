package dev.nickolaj.pocketnix.engine.disk

import dev.nickolaj.pocketnix.core.FakeContext
import dev.nickolaj.pocketnix.core.OtherProcess
import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Another process of the app's, with the disk. */
object OtherHolder {
    @JvmStatic
    fun main(args: Array<String>) {
        DiskLock.take(FakeContext(File(args[0])), args[1])
        OtherProcess.serve()
    }
}

/** What another process sees of this one's lock. */
object OtherAsker {
    @JvmStatic
    fun main(args: Array<String>) {
        OtherProcess.serve { DiskLock.heldElsewhere(FakeContext(File(args[0]))).toString() }
    }
}

class DiskLockTest {
    private val dir = Files.createTempDirectory("disk-lock").toFile()
    private val context = FakeContext(dir)

    @After
    fun cleanUp() {
        dir.deleteRecursively()
    }

    private fun heldBy(holder: String) = OtherProcess(OtherHolder::class.java, dir.path, holder)

    @Test
    fun anotherProcessesLockNamesItsHolder() {
        assertNull("never taken", DiskLock.heldElsewhere(context))
        heldBy("qemu").use {
            assertEquals("qemu", DiskLock.heldElsewhere(context))
            assertFalse(DiskLock.heldHere(context))
            // The same holder's name in another process is another holder.
            for (holder in listOf("avf", "qemu")) {
                val busy = assertThrows(DiskBusy::class.java) { DiskLock.take(context, holder) }
                assertTrue(busy.message, "qemu" in busy.message!!)
            }
            assertEquals("a refused take leaves nothing held here", "qemu", DiskLock.heldElsewhere(context))
        }
    }

    @Test
    fun aDeadProcessHoldsNothing() {
        heldBy("avf").kill()
        assertNull(DiskLock.heldElsewhere(context))
        DiskLock.take(context, "qemu")
        DiskLock.letGo(context, "qemu")
    }

    @Test
    fun askingWhileHoldingKeepsTheLock() {
        DiskLock.take(context, "avf")
        assertNull("it's held here", DiskLock.heldElsewhere(context))
        assertTrue(DiskLock.heldHere(context))
        DiskLock.take(context, "avf")
        OtherProcess(OtherAsker::class.java, dir.path).use { assertEquals("avf", it.ask()) }
        DiskLock.letGo(context, "avf")
        assertFalse(DiskLock.heldHere(context))
        OtherProcess(OtherAsker::class.java, dir.path).use { assertEquals("null", it.ask()) }
    }

    @Test
    fun anotherHolderHereIsRefused() {
        DiskLock.take(context, "avf")
        assertThrows(DiskBusy::class.java) { DiskLock.take(context, "checkpoint") }
        DiskLock.letGo(context, "checkpoint")
        assertThrows("not its to let go of", DiskBusy::class.java) { DiskLock.take(context, "checkpoint") }
        DiskLock.letGo(context, "avf")
        DiskLock.take(context, "checkpoint")
        DiskLock.letGo(context, "checkpoint")
    }

    @Test
    fun anUnusableLockFileStillCountsHere() {
        File(dir, "disk.lock").mkdir()
        val unusable = assertThrows(IOException::class.java) { DiskLock.take(context, "avf") }
        assertTrue("$unusable", unusable !is DiskBusy)
        assertThrows(DiskBusy::class.java) { DiskLock.take(context, "qemu") }
        DiskLock.letGo(context, "avf")
        assertTrue(assertThrows(IOException::class.java) { DiskLock.take(context, "qemu") } !is DiskBusy)
        DiskLock.letGo(context, "qemu")
    }
}
