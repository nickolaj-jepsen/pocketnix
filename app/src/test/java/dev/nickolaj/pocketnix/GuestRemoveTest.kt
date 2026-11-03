package dev.nickolaj.pocketnix

import android.content.Context
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.dirIn
import dev.nickolaj.pocketnix.gui.PrefsOverrideStore
import dev.nickolaj.pocketnix.hostfs.SharedFolder
import dev.nickolaj.pocketnix.managed.ManagedPrefs
import java.io.File
import java.nio.file.Files
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test

/** A remove takes all a remote keeps here, and nothing else. */
class GuestRemoveTest {
    private val root = Files.createTempDirectory("guest-remove").toFile()
    private val files = File(root, "files").apply { mkdirs() }
    private val outside = File(root, "outside").apply { writeText("not the app's to delete") }
    private val disk = File(files, "disk.img").apply { writeText("the guest's disk") }
    private val phone = RigAgent()
    private val rig = GuestRig(files, phone.dialer)

    @After
    fun tearDown() {
        rig.close()
        phone.close()
        root.deleteRecursively()
    }

    private fun remote(id: String) = GuestRecord.Remote(id, id, GuestRecord.Transport.TCP, "127.0.0.1", 1, "", "", null).also(rig.store::put)

    /** [g]'s data through the real stores, with folders on [uris]. */
    private fun keep(g: GuestRecord, vararg uris: String) {
        val context = rig.context
        rig.settings.of(g).memoryMb = 1024
        ManagedPrefs(context) { g }.packages = setOf("hello")
        PrefsOverrideStore(context) { g }.save("firefox", dev.nickolaj.pocketnix.gui.AppOverride(dev.nickolaj.pocketnix.gui.SizePreset.DESKTOP))
        val list = JSONArray(uris.mapIndexed { i, u -> JSONObject().put("name", "f$i").put("uri", u).put("writable", true) })
        context.getSharedPreferences(g.prefsName("host-folders"), Context.MODE_PRIVATE).edit().putString("folders", list.toString()).apply()
        File(g.dirIn(files), "gui/icons").mkdirs()
        File(g.dirIn(files), "gui/apps.json").writeText("{}")
        File(g.dirIn(files), "pending-uploads").mkdirs()
        File(g.dirIn(files), "pending-uploads/abc").writeText("a kept save")
    }

    @Test
    fun aRemoveLeavesNothingOfTheGuestBehind() {
        val local = rig.store.local
        val desk = remote("desk")
        val other = remote("other")
        keep(local)
        keep(desk)
        keep(other)

        assertTrue(rig.onHost { rig.active.remove("desk") })

        assertNull(rig.store.find("desk"))
        assertFalse(File(files, "guests/desk").exists())
        assertFalse("no file of its name: ${rig.context.prefsNames}", rig.context.prefsNames.any { it.endsWith("-desk") })
        assertFalse(File(files, "guests.json").readText().contains("desk"))
        // Everyone else's stays.
        assertTrue(File(files, "guests/other/gui/apps.json").exists())
        assertTrue("settings-other" in rig.context.prefsNames)
        assertTrue("settings" in rig.context.prefsNames)
        assertEquals("the guest's disk", disk.readText())
        assertEquals(1024, rig.settings.of(local).memoryMb)
        assertEquals(setOf("hello"), ManagedPrefs(rig.context) { other }.packages)
    }

    @Test
    fun filesThatWontGoFailTheRemoveAndSaySoAndItCanRunAgain() {
        val desk = remote("desk")
        keep(desk)
        val stuck = File(files, "guests/desk/gui")
        stuck.setWritable(false)
        try {
            assumeFalse("root deletes regardless", Files.isWritable(stuck.toPath()))
            assertFalse(rig.store.deleteFiles("desk"))
            assertFalse(rig.onHost { rig.active.remove("desk") })
            assertEquals("the record stays, to run again", desk, rig.store.find("desk"))
            assertEquals(desk, rig.active.removeFailed.value)
        } finally {
            stuck.setWritable(true)
        }
        assertTrue(rig.onHost { rig.active.remove("desk") })
        assertNull(rig.store.find("desk"))
        assertNull(rig.active.removeFailed.value)
    }

    @Test
    fun aSafPermissionGoesOnlyWhenNoOtherGuestUsesIt() {
        val local = rig.store.local
        val desk = remote("desk")
        val other = remote("other")
        keep(local, "content://tree/withLocal")
        keep(other, "content://tree/withOther")
        keep(desk, "content://tree/withLocal", "content://tree/withOther", "content://tree/deskOnly", "content://tree/deskOnly")

        rig.onHost { rig.active.remove("desk") }

        assertEquals(listOf("content://tree/deskOnly"), rig.grants.released.toList())
    }

    @Test
    fun stopSharingAFolderReleasesItOnlyWhenNoOtherGuestUsesIt() {
        val desk = remote("desk")
        keep(rig.store.local, "content://tree/shared", "content://tree/localOnly")
        keep(desk, "content://tree/shared")
        rig.folders.reload()

        rig.folders.remove(SharedFolder("f0", "content://tree/shared", true))
        assertEquals("the remote's list still names it", emptyList<String>(), rig.grants.released.toList())
        rig.folders.remove(SharedFolder("f1", "content://tree/localOnly", true))
        assertEquals(listOf("content://tree/localOnly"), rig.grants.released.toList())
    }

    @Test
    fun theActiveRemoteGoesAfterASwitchToTheLocalGuest() {
        val desk = RigAgent()
        try {
            rig.onHost { rig.active.tcpExtra("127.0.0.1:${desk.port}") }
            val id = rig.store.active.value.id
            rig.await("the remote's tab") { desk.tabsOpened.get() == 1 }

            assertTrue(rig.onHost { rig.active.remove(id) })

            assertEquals(GuestRecord.LOCAL_ID, rig.store.active.value.id)
            assertNull(rig.store.find(id))
            rig.await("its tab ending") { desk.tabsEnded.get() == 1 }
            assertEquals("the local VM isn't booted for it", dev.nickolaj.pocketnix.core.VmState.Stopped, rig.local.state.value)
        } finally {
            desk.close()
        }
    }

    @Test
    fun theLocalGuestCanNeverGo() {
        keep(rig.store.local)
        assertFalse(rig.onHost { rig.active.remove(GuestRecord.LOCAL_ID) })
        assertFalse(rig.store.remove(GuestRecord.LOCAL_ID))
        assertFalse(rig.store.deleteFiles(GuestRecord.LOCAL_ID))
        assertEquals(GuestRecord.LOCAL_ID, rig.store.local.id)
        assertEquals("the guest's disk", disk.readText())
        assertTrue(File(files, "gui/apps.json").exists())
        assertTrue("settings" in rig.context.prefsNames)
    }

    /** A stored or passed id goes into `guests/<id>`: none leads out of it. */
    @Test
    fun aCraftedIdEscapesNothing() {
        File(files, "guests/victim").mkdirs()
        File(files, "guests/victim/kept").writeText("another guest's")
        val crafted = listOf("../..", "..", ".", "", "../outside", "../../outside", "victim/..", "a/../../..", "../disk.img", "/", "/etc", "..\\..", "UPPER", "a\u0000b", "a".repeat(65))
        for (id in crafted) {
            assertFalse(id, rig.store.deleteFiles(id))
            assertFalse(id, rig.onHost { rig.active.remove(id) })
            assertThrows(id, IllegalArgumentException::class.java) { rig.store.put(GuestRecord.Remote(id, "x", GuestRecord.Transport.TCP, "h", 1, "", "", null)) }
        }
        assertTrue(outside.exists())
        assertTrue(disk.exists())
        assertTrue(File(files, "guests/victim/kept").exists())
    }

    /** One stored in `guests.json` never makes it into the list, so nothing can delete by it. */
    @Test
    fun aCraftedIdInTheListIsRefusedOnLoad() {
        val list = JSONObject().put("active", "../..").put(
            "guests",
            JSONArray().put(JSONObject().put("kind", "remote").put("id", "../..").put("name", "evil").put("transport", "tcp").put("host", "h").put("port", 1))
        )
        File(files, "guests.json").writeText(list.toString())
        val store = dev.nickolaj.pocketnix.core.GuestStore(files, "avf")
        assertEquals(listOf(GuestRecord.LOCAL_ID), store.guests.value.map { it.id })
        assertEquals(GuestRecord.LOCAL_ID, store.active.value.id)
        assertFalse(store.remove("../.."))
        assertTrue(disk.exists())
    }

    @Test
    fun aLinkInTheWayLeadsNowhere() {
        File(files, "guests").mkdirs()
        Files.createSymbolicLink(File(files, "guests/evil").toPath(), files.toPath())
        assertFalse("its directory leads elsewhere", rig.store.deleteFiles("evil"))
        assertTrue(disk.exists())

        val inner = File(files, "guests/inner").apply { mkdirs() }
        Files.createSymbolicLink(File(inner, "up").toPath(), files.toPath())
        File(inner, "mine").writeText("the guest's")
        assertTrue(rig.store.deleteFiles("inner"))
        assertFalse(inner.exists())
        assertTrue("a link inside goes, not what it points at", disk.exists())

        // Or the teardown's deleteRecursively follows it back into the directory it's deleting, and can trip over itself.
        Files.delete(File(files, "guests/evil").toPath())
    }
}
