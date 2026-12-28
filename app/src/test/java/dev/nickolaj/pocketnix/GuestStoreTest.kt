package dev.nickolaj.pocketnix

import android.content.Context
import dev.nickolaj.pocketnix.core.AppInfo
import dev.nickolaj.pocketnix.core.FakeContext
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStore
import dev.nickolaj.pocketnix.core.HostKeyRefusal
import dev.nickolaj.pocketnix.core.dirIn
import dev.nickolaj.pocketnix.engine.disk.DiskImage
import dev.nickolaj.pocketnix.gui.AppCatalog
import dev.nickolaj.pocketnix.gui.PrefsOverrideStore
import dev.nickolaj.pocketnix.hostfs.SharedFolders
import dev.nickolaj.pocketnix.managed.ManagedPrefs
import java.io.File
import java.nio.file.Files
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The guest list across installs: an upgrade moves nothing, and no state of the list can cost the local guest. */
class GuestStoreTest {
    private val testInputs = KnobInputs(AppInfo("1.0", true), emptySet())
    private val files = Files.createTempDirectory("guest-store").toFile()

    @After
    fun tearDown() {
        files.deleteRecursively()
    }

    private val desk = GuestRecord.Remote("desk", "Desk", GuestRecord.Transport.SSH, "desk.lan", 22, "me", "/run/user/1000/pocketnix/agent.sock", "SHA256:abc")

    private fun store(seed: () -> GuestStore.Seed = { GuestStore.Seed() }) = GuestStore(files, "avf", seed)

    @Test
    fun anSshMachineIsFoundByItsAddressOrAdded() {
        val s = store()
        val added = s.ssh("desk.lan", 22, "me")!!
        assertEquals(added, s.find(added.id))
        assertEquals(GuestRecord.Transport.SSH, added.transport)
        assertNull("pinned on first use", added.hostKey)
        assertEquals("asked of the machine", "", added.socketPath)
        assertEquals(added, s.ssh("desk.lan", 22, "me"))
        assertNotEquals("another user is another login", added.id, s.ssh("desk.lan", 22, "you")!!.id)
        assertNotEquals(added.id, s.ssh("desk.lan", 2222, "me")!!.id)
    }

    @Test
    fun anSshMachineNeedsAnAddress() {
        val s = store()
        for ((host, port, user) in listOf(Triple("", 22, "me"), Triple("desk", 22, ""), Triple("desk", 0, "me"), Triple("desk", 70000, "me"), Triple("de sk", 22, "me"))) {
            assertNull("$host:$port $user", s.ssh(host, port, user))
        }
        assertEquals(1, s.guests.value.size)
    }

    /** The files an install from before guest records has, by C7's names. */
    private fun todaysFiles(): Map<String, String> {
        val contents = mapOf(
            "disk.img" to "the guest's disk",
            "disk.img.part" to "half a disk",
            "disk.balloon" to "12345",
            "pending-uploads/abc" to "a kept save",
            "pending-uploads/abc.path" to "home/me/notes",
            "gui/apps.json" to """{"apps":[{"id":"firefox","name":"Firefox"}],"recent":["firefox"]}""",
            "gui/icons/k-96.png" to "icon",
            "packages/index.json" to "{}"
        )
        for ((path, text) in contents) File(files, path).apply { parentFile?.mkdirs() }.writeText(text)
        return contents
    }

    /** Every file under the files directory but the list's own, with its bytes and inode. */
    private fun snapshot(): Map<String, Pair<String, Any?>> = files.walkTopDown().filter { it.isFile && !it.name.startsWith("guests.json") }.associate {
        it.relativeTo(files).path to (it.readText() to Files.readAttributes(it.toPath(), "unix:ino")["ino"])
    }

    @Test
    fun aPinnedHostKeyLastsAndNeedsTheExpectedOldOne() {
        store().put(desk)
        val refusal = HostKeyRefusal(desk.id, desk.host, desk.port, "SHA256:abc", "SHA256:new")
        assertFalse("a pin shown against another key confirms nothing", store().pinHostKey(refusal.copy(pinned = "SHA256:other")))
        assertFalse("nor on a guest that's gone", store().pinHostKey(refusal.copy(guest = "gone")))
        assertFalse("nor at another address than the record has", store().pinHostKey(refusal.copy(host = "old.lan")))
        assertFalse(store().pinHostKey(refusal.copy(port = 2222)))
        assertEquals("SHA256:abc", (store().find(desk.id) as GuestRecord.Remote).hostKey)

        assertTrue(store().pinHostKey(refusal))
        assertEquals("SHA256:new", (store().find(desk.id) as GuestRecord.Remote).hostKey)
    }

    /** A form opened before a pin landed carries the old one: an edit never writes a pin. */
    @Test
    fun anEditKeepsTheStoresPin() {
        val s = store()
        s.put(desk.copy(hostKey = "SHA256:now"))
        s.edit(desk.copy(name = "Renamed", hostKey = null))
        val stored = s.find(desk.id) as GuestRecord.Remote
        assertEquals("Renamed", stored.name)
        assertEquals("SHA256:now", stored.hostKey)
    }

    @Test
    fun watchSurvivesAReload() {
        val s = store()
        s.put(desk)
        assertFalse("off until asked for", (store().find(desk.id) as GuestRecord.Remote).watch)
        assertTrue(s.setWatch(desk.id, true))
        assertEquals(desk.copy(watch = true), store().find(desk.id))
        assertTrue(s.setWatch(desk.id, false))
        assertEquals(desk, store().find(desk.id))
    }

    /** A form may have opened before the switch moved. */
    @Test
    fun anEditKeepsTheWatch() {
        val s = store()
        s.put(desk)
        s.setWatch(desk.id, true)
        s.edit(desk.copy(name = "Renamed"))
        assertEquals(desk.copy(name = "Renamed", watch = true), s.find(desk.id))
    }

    @Test
    fun theLocalGuestCantBeWatched() {
        val s = store()
        val before = s.guests.value
        assertFalse(s.setWatch(GuestRecord.LOCAL_ID, true))
        assertFalse("nor one that's gone", s.setWatch("gone", true))
        assertEquals(before, s.guests.value)
    }

    @Test
    fun anAddedMachineWithAKnownAddressIsTheKnownOne() {
        val s = store()
        val first = s.addSsh(GuestStore.sshRecord("desk.lan", 22, "me").copy(name = "Desk"))
        assertEquals(first, s.addSsh(GuestStore.sshRecord("desk.lan", 22, "me").copy(name = "Again")))
        assertEquals(2, s.guests.value.size)
    }

    @Test
    fun aMachineIsKnownByUserHostAndPort() {
        val s = store()
        val desk = GuestStore.sshRecord("desk.lan", 22, "me")
        assertNull(s.knownSsh(desk))
        s.addSsh(desk.copy(name = "Desk"))
        assertEquals("Desk", s.knownSsh(desk.copy(name = "Again"))?.name)
        for (other in listOf(desk.copy(user = "you"), desk.copy(host = "lab.lan"), desk.copy(port = 2222))) assertNull(s.knownSsh(other))
    }

    @Test
    fun anInstallFromBeforeGuestRecordsBecomesTheLocalRecordWithNothingMoved() {
        val contents = todaysFiles()
        val context = FakeContext(files)
        context.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putInt("memoryMb", 4096).apply()
        context.getSharedPreferences("managed", Context.MODE_PRIVATE).edit().putString("selections", """{"user":"me","services":{}}""").apply()
        context.getSharedPreferences("gui-apps", Context.MODE_PRIVATE).edit().putString("firefox", """{"size":"desktop"}""").apply()
        context.getSharedPreferences("host-folders", Context.MODE_PRIVATE).edit().putString("folders", """[{"name":"Books","uri":"content://tree/books","writable":true}]""").apply()
        val before = snapshot()

        val store = store()

        val local = store.active.value
        assertEquals(listOf<GuestRecord>(local), store.guests.value)
        assertEquals(GuestRecord.LOCAL_ID, local.id)
        assertTrue(local is GuestRecord.Local)
        // Today's names, as literals: another name would strand the data under them.
        for (base in listOf("settings", "managed", "gui-apps", "host-folders")) assertEquals(base, local.prefsName(base))
        assertEquals(files, local.dirIn(files))
        assertEquals(before, snapshot())
        assertEquals(contents.keys, snapshot().keys)
        assertFalse("nothing moved into a guest's directory", File(files, "guests").exists())

        // Each store reads what was there through the record.
        assertEquals(4096, Settings(context, local, testInputs).memoryMb)
        assertEquals("me", ManagedPrefs(context) { local }.selections?.user)
        assertEquals(setOf("firefox"), PrefsOverrideStore(context) { local }.load().keys)
        assertEquals(listOf("Books"), SharedFolders(context, { local }, { listOf(local) }, RecordedGrants()).folders.value.map { it.name })
        assertEquals(listOf("firefox"), AppCatalog(File(local.dirIn(files), "gui")).apps.map { it.id })
        assertEquals(File(files, "disk.img"), DiskImage.file(context))
    }

    @Test
    fun aMissingListStartsWithTheLocalGuestAndIsThereNextTime() {
        val first = store()
        assertEquals(GuestRecord.LOCAL_ID, first.active.value.id)
        assertTrue(File(files, "guests.json").isFile)
        assertEquals(first.guests.value, store().guests.value)
    }

    @Test
    fun anUnreadableListCostsTheRemotesButNotTheLocalGuest() {
        todaysFiles()
        File(files, "guests/desk").mkdirs()
        File(files, "guests/desk/kept").writeText("the remote's")
        for (bad in listOf("not json at all", """{"version":1,"active":"desk","guests":[{"kind":"local","id":"loc""", "")) {
            File(files, "guests.json").writeText(bad)
            val before = snapshot()

            val store = store()

            assertEquals(bad, GuestRecord.LOCAL_ID, store.active.value.id)
            assertEquals(bad, listOf(GuestRecord.LOCAL_ID), store.guests.value.map { it.id })
            assertEquals(bad, before, snapshot())
            assertEquals("kept for whoever looks", bad, File(files, GuestStore.ASIDE).readText())
        }
    }

    @Test
    fun aListWithoutTheLocalGuestStillHasIt() {
        File(files, "guests.json").writeText(JSONObject().put("active", "gone").put("guests", org.json.JSONArray()).toString())
        val store = store()
        assertEquals(GuestRecord.LOCAL_ID, store.active.value.id)
        assertEquals("Phone VM", store.local.name)
    }

    @Test
    fun theLocalGuestsOldDefaultNameIsTheNewOne() {
        fun named(name: String): String {
            File(files, "guests.json").writeText("""{"version":1,"active":"local","guests":[{"id":"local","name":"$name","kind":"local","engine":"avf"}]}""")
            return store().local.name
        }
        assertEquals("Phone VM", named("This phone"))
        assertEquals("Pixel", named("Pixel"))
        assertEquals("Phone VM", named(""))
    }

    @Test
    fun theOldDefaultIsANameToChoose() {
        val store = store()
        store.edit(store.local.copy(name = "This phone"))
        assertEquals("This phone", store().local.name)
    }

    @Test
    fun entriesItCantUseAreLeftOutAndTheRestKept() {
        store().put(desk)
        val list = JSONObject(File(files, "guests.json").readText())
        val guests = list.getJSONArray("guests")
        guests.put(JSONObject().put("kind", "remote").put("id", "../../evil").put("transport", "tcp").put("host", "h").put("port", 1))
        guests.put(JSONObject().put("kind", "remote").put("id", "local").put("transport", "tcp").put("host", "h").put("port", 1))
        guests.put(JSONObject().put("kind", "remote").put("id", "fine").put("transport", "pigeon").put("host", "h").put("port", 1))
        guests.put(JSONObject().put("kind", "cloud").put("id", "other"))
        guests.put("not an object")
        File(files, "guests.json").writeText(list.toString())

        assertEquals(listOf(GuestRecord.LOCAL_ID, "desk"), store().guests.value.map { it.id })
        assertTrue("a copy of what was there", File(files, GuestStore.ASIDE).readText().contains("evil"))
    }

    @Test
    fun anActiveGuestThatIsGoneMeansTheLocalOne() {
        store().put(desk)
        val list = JSONObject(File(files, "guests.json").readText()).put("active", "gone")
        File(files, "guests.json").writeText(list.toString())
        assertEquals(GuestRecord.LOCAL_ID, store().active.value.id)
    }

    @Test
    fun everyFieldAndTheActiveGuestSurviveARestart() {
        val first = store()
        first.put(desk)
        assertTrue(first.activate("desk"))
        val next = store()
        assertEquals(desk, next.active.value)
        assertEquals(desk, next.find("desk"))
        val noKey = desk.copy(id = "new", hostKey = null)
        next.put(noKey)
        assertNull((store().find("new") as GuestRecord.Remote).hostKey)
    }

    /** A crash can leave the temporary file: it's never read, and the list stays whole. */
    @Test
    fun anInterruptedWriteLeavesTheListAsItWas() {
        store().put(desk)
        File(files, "guests.json.tmp").writeText("""{"guests":[{"kind":"loc""")
        val next = store()
        assertEquals(listOf(GuestRecord.LOCAL_ID, "desk"), next.guests.value.map { it.id })
        next.activate("desk")
        assertFalse("a write takes it over", File(files, "guests.json.tmp").exists())
        assertEquals("desk", store().active.value.id)
    }

    /** A write that can't finish (here, a directory in the way of the temporary file) leaves the old list, and throws nothing. */
    @Test
    fun aFailedWriteKeepsTheOldList() {
        val first = store()
        first.put(desk)
        File(files, "guests.json.tmp").mkdir()
        first.activate("desk")
        assertEquals("the app goes on with it", "desk", first.active.value.id)
        File(files, "guests.json.tmp").delete()
        assertEquals(GuestRecord.LOCAL_ID, store().active.value.id)
        assertEquals(desk, store().find("desk"))
    }

    /** What an older APK reads stays put and in force whatever this one did: it never opens the list. */
    @Test
    fun aDowngradeFindsTheLocalGuestsNamesAsTheyWere() {
        todaysFiles()
        val context = FakeContext(files)
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        prefs.edit().putInt("memoryMb", 4096).putBoolean("tcpBackend", true).putString("tcpAddress", "10.0.2.2:9100").apply()
        val before = snapshot()

        val store = store { legacyTcpSeed(SharedKnobPrefs(prefs), debug = true) }
        val remote = store.active.value
        assertNotEquals("the seed's record is active", GuestRecord.LOCAL_ID, remote.id)
        val settings = Settings(context, remote, testInputs)
        settings.memoryMb = 1024
        File(remote.dirIn(files), "gui").mkdirs()

        assertEquals(4096, prefs.getInt("memoryMb", 0))
        assertTrue("the older app's TCP setting is still there", prefs.getBoolean("tcpBackend", false))
        assertEquals("10.0.2.2:9100", prefs.getString("tcpAddress", null))
        assertEquals(before, snapshot())
    }

    @Test
    fun aSeedIsReadOnlyWithoutAList() {
        val seeded = GuestStore.Seed(listOf(desk), "desk")
        assertEquals("desk", store { seeded }.active.value.id)
        store().activate(GuestRecord.LOCAL_ID)
        val next = store { error("there's a list") }
        assertEquals(GuestRecord.LOCAL_ID, next.active.value.id)
    }
}
