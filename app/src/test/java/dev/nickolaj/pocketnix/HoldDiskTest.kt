package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.engine.disk.DiskClaim
import dev.nickolaj.pocketnix.engine.disk.DiskLock
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** [ActiveGuest.holdDisk]: the local VM is down while its disk is worked on, and comes back as it should. */
class HoldDiskTest {
    private val files = Files.createTempDirectory("hold-disk").toFile()
    private val phone = RigAgent()

    /** What happened, in order. */
    private val events = CopyOnWriteArrayList<String>()

    /** Why the claim fails, or null. */
    @Volatile private var refusal: IOException? = null

    @Volatile private var mayBoot = true

    private val claim = object : DiskClaim {
        override fun take() {
            refusal?.let { throw it }
            events += "take"
        }

        override fun letGo() {
            events += "let go"
        }
    }

    private val rig: GuestRig = GuestRig(files, phone.dialer, disk = claim, mayBoot = { mayBoot })

    init {
        rig.local.onStart = { events += "start" }
    }

    @After
    fun tearDown() {
        rig.close()
        phone.close()
        files.deleteRecursively()
    }

    /** A hold whose work waits for [free], with its failure if it had one. */
    private inner class Hold(claim: Boolean = true, private val answer: () -> Boolean = { true }) {
        private val free = CompletableDeferred<Unit>()
        private val done = CompletableDeferred<Throwable?>()

        init {
            rig.onHost {
                rig.launch {
                    val failure = runCatching {
                        rig.active.holdDisk(claim) {
                            events += "work"
                            free.await()
                            answer()
                        }
                    }.exceptionOrNull()
                    done.complete(failure)
                }
            }
        }

        fun awaitWork() = rig.await("the work") { "work" in events }

        fun end(): Throwable? {
            free.complete(Unit)
            rig.await("the hold's end") { done.isCompleted }
            @Suppress("OPT_IN_USAGE")
            return done.getCompleted()
        }
    }

    /** Its poweroff is answered and not done, so a stop of it ends by [GuestRig.local]'s state. */
    private fun boot() {
        rig.onHost { rig.active.start() }
        rig.await("the link") { rig.control.link.value is ControlChannel.Link.Up }
        events.clear()
    }

    private fun awaitPoweroff() {
        rig.await("the poweroff") { "poweroff" in phone.asked }
        rig.onHost { rig.local.state.value = VmState.Stopped }
    }

    @Test
    fun aStartWaitsForTheDisk() {
        val hold = Hold()
        hold.awaitWork()
        assertTrue("something has to keep the process", rig.keptAlive > 0)
        val prepared = mutableListOf<String>()
        rig.onHost { rig.active.start { prepared += "first" } }
        rig.onHost { rig.active.start { prepared += "last" } }
        assertTrue("the phone's boot waits too", rig.onHost { rig.active.startLocal() })
        assertEquals(VmState.Stopped, rig.local.state.value)

        assertNull(hold.end())
        assertFalse(rig.active.diskHeld.value)
        assertEquals(VmState.Running, rig.local.state.value)
        assertEquals(listOf("last"), prepared)
        assertEquals(listOf("take", "work", "let go", "start"), events)
    }

    /** The guest goes down by its agent first, and its own start would find its disk taken. */
    @Test
    fun theClaimGoesBeforeTheRestart() {
        boot()
        val hold = Hold()
        rig.await("the stop showing") { rig.active.stopping.value }
        assertEquals("no work under a running VM", emptyList<String>(), events)
        awaitPoweroff()
        hold.awaitWork()
        assertFalse(rig.active.stopping.value)
        assertNull(hold.end())
        assertEquals(listOf("take", "work", "let go", "start"), events)
        assertEquals("no hard stop", 0, rig.local.forceStops)
    }

    @Test
    fun theVmComesBackAfterTheWorksFailure() {
        boot()
        val hold = Hold(claim = false) { throw IOException("no room") }
        awaitPoweroff()
        hold.awaitWork()
        assertEquals("no room", hold.end()?.message)
        assertFalse(rig.active.diskHeld.value)
        assertEquals("without a claim", listOf("work", "start"), events)
    }

    @Test
    fun aVmThatWasOffStaysOff() {
        val hold = Hold()
        hold.awaitWork()
        assertNull(hold.end())
        assertEquals(listOf("take", "work", "let go"), events)
    }

    @Test
    fun aVmOnItsWayDownStaysOff() {
        boot()
        rig.onHost { rig.active.stop() }
        val hold = Hold()
        awaitPoweroff()
        hold.awaitWork()
        assertNull(hold.end())
        assertEquals(VmState.Stopped, rig.local.state.value)
    }

    /** It drops what was asked for before it, the restart of a VM that was up included, and nothing after it. */
    @Test
    fun aStopDropsTheQueuedStart() {
        boot()
        val hold = Hold()
        awaitPoweroff()
        hold.awaitWork()
        rig.onHost { rig.active.stop() }
        assertNull(hold.end())
        assertEquals(VmState.Stopped, rig.local.state.value)

        events.clear()
        val next = Hold()
        next.awaitWork()
        rig.onHost {
            rig.active.start()
            rig.active.stop()
            rig.active.start()
        }
        assertNull(next.end())
        assertEquals(VmState.Running, rig.local.state.value)
    }

    @Test
    fun aDiskThatMustntBootStaysOff() {
        boot()
        val hold = Hold { false }
        awaitPoweroff()
        hold.awaitWork()
        rig.onHost { rig.active.start() }
        assertNull(hold.end())
        assertEquals(listOf("take", "work", "let go"), events)

        mayBoot = false
        val prepared = mutableListOf<String>()
        rig.onHost { rig.active.start { prepared += "the boot menu" } }
        assertFalse(rig.onHost { rig.active.startLocal() })
        assertEquals(VmState.Stopped, rig.local.state.value)
        assertEquals("no boot, so nothing to prepare", emptyList<String>(), prepared)
        mayBoot = true
        rig.onHost { rig.active.start() }
        assertEquals(VmState.Running, rig.local.state.value)
    }

    /** A VM that was given up on, or is running for all the app knows, may still write. */
    @Test
    fun anUnconfirmedStopRefusesTheWork() {
        DiskLock.claim(rig.context, "avf").take()
        refusal = assertThrows(IOException::class.java) { DiskLock.claim(rig.context, "checkpoint").take() }
        boot()
        val hold = Hold()
        awaitPoweroff()
        assertTrue(hold.end() is IOException)
        assertEquals("the VM comes back", listOf("let go", "start"), events)
        DiskLock.claim(rig.context, "avf").letGo()
    }

    @Test
    fun theWorkStartsOnceTheVmHasLetGo() {
        DiskLock.claim(rig.context, "avf").take()
        refusal = assertThrows(IOException::class.java) { DiskLock.claim(rig.context, "checkpoint").take() }
        DiskLock.claim(rig.context, "avf").letGo()
        val hold = Hold()
        rig.await("the hold") { rig.active.diskHeld.value }
        assertFalse("work" in events)
        refusal = null
        hold.awaitWork()
        assertNull(hold.end())
    }

    /** A claim that other processes can't see is none. */
    @Test
    fun anUnusableLockRefusesTheWork() {
        refusal = IOException("the lock file is gone")
        assertEquals("the lock file is gone", Hold().end()?.message)
        assertEquals(listOf("let go"), events)
    }

    @Test
    fun aSwitchIsRefusedWhileTheDiskIsHeld() {
        val desk = GuestRecord.Remote("desk", "Desk", GuestRecord.Transport.TCP, "127.0.0.1", 1, "", "", null)
        rig.store.put(desk)
        val hold = Hold()
        hold.awaitWork()
        assertFalse(rig.onHost { rig.active.activate(desk.id) })
        assertTrue(rig.active.switchBlocked() != null)
        assertTrue("one at a time", Hold().end() is IllegalStateException)
        assertTrue("which leaves the first its disk", rig.active.diskHeld.value)
    }

    /** [HostBehindTest] has the VM stopped and started again behind one. */
    @Test
    fun aRemoteInFrontIsNoPartOfTheHold() {
        rig.store.put(GuestRecord.Remote("desk", "Desk", GuestRecord.Transport.TCP, "127.0.0.1", 1, "", "", null))
        rig.onHost { rig.active.activate("desk", connect = false) }
        val hold = Hold()
        hold.awaitWork()
        rig.onHost { rig.active.start() }
        rig.await("the remote's start, which waits for nothing") { rig.active.state.value == VmState.Running }
        assertTrue(rig.active.diskHeld.value)
        assertNull(hold.end())
        assertEquals("the VM was off and stays so", listOf("take", "work", "let go"), events)
    }
}
