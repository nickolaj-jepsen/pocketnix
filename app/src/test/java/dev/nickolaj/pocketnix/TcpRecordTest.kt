package dev.nickolaj.pocketnix

import android.content.Context
import dev.nickolaj.pocketnix.core.FakeContext
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStore
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** D45: the debug TCP engine is a record, `tcp`'s extra chooses it, and an install with it set keeps it. */
class TcpRecordTest {
    private val files = Files.createTempDirectory("tcp-record").toFile()
    private val phone = RigAgent()
    private val desk = RigAgent()
    private val rig = VmRig(files, phone.dialer)

    @After
    fun tearDown() {
        rig.close()
        phone.close()
        desk.close()
        files.deleteRecursively()
    }

    private fun extra(raw: Any?) = rig.onMain { rig.vm.active.tcpExtra(raw) }

    private fun remotes() = rig.vm.guests.value.filterIsInstance<GuestRecord.Remote>()

    @Test
    fun anAddressCreatesAndActivatesARecordThatConnects() {
        extra("127.0.0.1:${desk.port}")

        val record = rig.vm.active.guest.value as GuestRecord.Remote
        assertEquals(GuestRecord.Transport.TCP, record.transport)
        assertEquals("127.0.0.1", record.host)
        assertEquals(desk.port, record.port)
        assertTrue("its id is safe as a file name: ${record.id}", GuestStore.isSafeId(record.id))
        rig.await("its agent") { desk.controlOpened.get() >= 1 }
    }

    @Test
    fun theSameAddressSelectsItsRecord() {
        extra("127.0.0.1:${desk.port}")
        val first = rig.vm.active.guest.value
        extra("")
        extra("127.0.0.1:${desk.port}")
        assertEquals(first, rig.vm.active.guest.value)
        assertEquals(1, remotes().size)
    }

    @Test
    fun anotherAddressIsAnotherRecord() {
        extra("127.0.0.1:${desk.port}")
        val first = rig.vm.active.guest.value
        extra("127.0.0.2:${desk.port}")
        assertNotEquals(first.id, rig.vm.active.guest.value.id)
        assertEquals(2, remotes().size)
    }

    @Test
    fun anEmptyExtraActivatesTheLocalGuest() {
        extra("127.0.0.1:${desk.port}")
        extra("")
        assertEquals(GuestRecord.LOCAL_ID, rig.vm.active.guest.value.id)
        assertEquals("the record stays for next time", 1, remotes().size)
    }

    @Test
    fun anAbsentExtraLeavesTheActiveGuest() {
        extra("127.0.0.1:${desk.port}")
        val active = rig.vm.active.guest.value
        extra(null)
        extra(5)
        assertEquals(active, rig.vm.active.guest.value)
        assertEquals(1, remotes().size)
    }

    @Test
    fun anAddressWithoutAHostChangesNothing() {
        extra(":9100")
        assertEquals(GuestRecord.LOCAL_ID, rig.vm.active.guest.value.id)
        assertTrue(remotes().isEmpty())
    }

    @Test
    fun aReleaseBuildIgnoresIt() {
        GuestRig(Files.createTempDirectory("tcp-release").toFile(), phone.dialer, debug = false).use { release ->
            release.onHost { release.active.tcpExtra("127.0.0.1:${desk.port}") }
            assertEquals(GuestRecord.LOCAL_ID, release.store.active.value.id)
            assertEquals(1, release.store.guests.value.size)
        }
    }

    private fun legacy(backend: Boolean?, address: String?, debug: Boolean = true): GuestStore.Seed {
        val prefs = FakeContext(files).getSharedPreferences("settings", Context.MODE_PRIVATE)
        val edit = prefs.edit()
        backend?.let { edit.putBoolean("tcpBackend", it) }
        address?.let { edit.putString("tcpAddress", it) }
        edit.apply()
        return legacyTcpSeed(SharedKnobPrefs(prefs), debug)
    }

    @Test
    fun anInstallWithTheBackendOnMigratesActive() {
        val seed = legacy(true, "192.168.1.5:9200")
        val record = seed.remotes.single()
        assertEquals("192.168.1.5" to 9200, record.host to record.port)
        assertEquals(GuestRecord.Transport.TCP, record.transport)
        assertEquals(record.id, seed.active)
    }

    @Test
    fun theDefaultAddressNeverStoredStillMigrates() {
        val record = legacy(true, null).remotes.single()
        assertEquals("10.0.2.2" to 9100, record.host to record.port)
    }

    @Test
    fun anAddressKeptWithTheBackendOffStaysARecordNotActive() {
        val seed = legacy(false, "192.168.1.5:9200")
        assertEquals("192.168.1.5", seed.remotes.single().host)
        assertEquals(GuestRecord.LOCAL_ID, seed.active)
    }

    @Test
    fun nothingSetMigratesNothing() {
        assertEquals(GuestStore.Seed(), legacy(null, null))
        assertEquals(GuestStore.Seed(), legacy(false, null))
    }

    @Test
    fun aReleaseBuildMigratesNothing() {
        assertEquals(GuestStore.Seed(), legacy(true, "192.168.1.5:9200", debug = false))
    }

    /** A record the user removed doesn't come back from the keys an older APK still reads. */
    @Test
    fun aRemovedRecordStaysRemoved() {
        val dir = Files.createTempDirectory("tcp-migrate").toFile()
        val seed = legacy(true, "192.168.1.5:9200")
        val first = GuestStore(dir, "avf") { seed }
        first.activate(GuestRecord.LOCAL_ID)
        assertTrue(first.remove(seed.active))
        assertFalse(GuestStore(dir, "avf") { seed }.guests.value.any { it is GuestRecord.Remote })
        dir.deleteRecursively()
    }
}
