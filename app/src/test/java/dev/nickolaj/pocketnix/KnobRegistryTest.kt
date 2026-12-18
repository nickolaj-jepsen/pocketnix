package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.core.AppInfo
import dev.nickolaj.pocketnix.core.Feature
import dev.nickolaj.pocketnix.core.FeatureHost
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.Knob
import dev.nickolaj.pocketnix.core.KnobScope
import dev.nickolaj.pocketnix.core.KnobType
import dev.nickolaj.pocketnix.core.Visibility
import kotlinx.coroutines.CoroutineScope
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class KnobRegistryTest {
    private class MemoryPrefs(val saved: MutableMap<String, Any> = HashMap()) : KnobPrefs {
        override fun readLong(key: String): Long? = saved[key] as? Long

        override fun read(key: String, type: KnobType): Any? = saved[key]?.takeIf {
            when (type) {
                KnobType.BOOL -> it is Boolean
                KnobType.INT -> it is Int
                KnobType.STRING, KnobType.ENUM -> it is String
            }
        }

        override fun write(key: String, value: Any) {
            saved[key] = value
        }

        override fun remove(key: String) {
            saved.remove(key)
        }
    }

    private val files = HashMap<String, MemoryPrefs>()

    private fun settings(guest: GuestRecord = GuestRecord.Local("phone", "avf"), debug: Boolean = true) = Settings(
        ::prefs,
        { guest },
        KnobInputs(AppInfo("1.0", debug), emptySet())
    )

    private fun prefs(name: String): KnobPrefs = files.getOrPut(name) { MemoryPrefs() }

    /** A machine the app keeps: [host], [port], [user] and the pinned key are what it is. */
    private fun remote(id: String, host: String = "desk.lan", port: Int = 22, user: String = "nick", hostKey: String? = "SHA256:desk") = GuestRecord.Remote(id, id.replaceFirstChar { it.uppercase() }, GuestRecord.Transport.SSH, host, port, user, "", hostKey)

    /** The record the app is connected to, which a consent names: an edit of the saved one reaches it only later. */
    @Volatile private var live: GuestRecord = GuestRecord.Local("phone", "avf")

    private fun optInKnob() = clipboardOptInKnob(::prefs, { live }) { writes++ }

    /** How many writes of the consent told the feature to forget what it kept for the machine. */
    private var writes = 0

    /** A feature that declares [knobs], as the app's do. */
    private class Declares(override val knobs: List<Knob<*>>) : Feature {
        override val id = "declares"

        override fun attach(host: FeatureHost, scope: CoroutineScope) {}

        override fun detach(closeWindows: Boolean) {}
    }

    private val knobs = KnobRegistry.all(listOf(Declares(listOf(KnobRegistry.audio, KnobRegistry.releaseUrl, KnobRegistry.guiHashes, KnobRegistry.keepScreenOn, KnobRegistry.textSize))))

    private fun Settings.start(vararg extras: Pair<String, Any>) = KnobRegistry.applyExtras(knobs, this, ::visible, null, mapOf(*extras)::get)

    private fun setKnob(s: Settings, id: String, text: String) = setKnob(s, knobs, id, text)

    @Test
    fun aKnobAFeatureDeclaresIsInTheListAndWorksAsAnyOther() {
        val engine = Knob("terminal.engine", KnobType.STRING, "termux", Visibility.Always, KnobScope.LIVE, perGuest = false, values = emptyList())
        val all = KnobRegistry.all(listOf(Declares(listOf(engine))))
        val s = settings()

        assertEquals("termux", listed(s, all).getValue("terminal.engine").getString("value"))
        assertEquals("ghostty", setKnob(s, all, "terminal.engine", "ghostty"))
        KnobRegistry.applyExtras(all, s, s::visible, null, mapOf("terminal.engine" to "other")::get)
        assertEquals("other", s[engine])
    }

    @Test
    fun twoKnobsCantShareAnId() {
        val one = Knob("x", KnobType.BOOL, false, Visibility.Always, KnobScope.LIVE, perGuest = false)
        val other = Knob("x", KnobType.INT, 0, Visibility.Always, KnobScope.LIVE, perGuest = false)
        assertThrows(IllegalStateException::class.java) { KnobRegistry.all(listOf(Declares(listOf(one, other)))) }
    }

    @Test
    fun valuesStoredUnderTodaysKeysReadBack() {
        files["settings"] = MemoryPrefs(
            mutableMapOf(
                "memoryMb" to 4096,
                "cpus" to 1,
                "network" to false,
                "audio" to true,
                "guestRam" to false,
                "releaseUrl" to "http://192.168.1.5:8000/",
                "guiHashes" to true,
                "startOnBoot" to true,
                "keepScreenOn" to true,
                "textSize" to 23,
                "wakeLocks" to false,
                "guestGpu" to true,
                "terminalColors" to """{"background":"#000000"}"""
            )
        )
        val s = settings()
        assertEquals(4096, s.memoryMb)
        assertEquals(1, s.cpus)
        assertFalse(s.network)
        assertTrue(s.audio)
        assertFalse(s.guestRam)
        assertEquals("http://192.168.1.5:8000/", s.releaseUrl)
        assertTrue(s.guiHashes)
        assertTrue(s.startOnBoot)
        assertTrue(s.keepScreenOn)
        assertEquals(23, s.textSize)
        assertFalse(s.wakeLocks)
        assertTrue(s.guestGpu)
        assertEquals(mapOf("background" to "#000000"), s.terminalColors)
    }

    @Test
    fun anAbsentExtraLeavesTheValueUnchanged() {
        val s = settings()
        s.memoryMb = 4096
        s.network = false
        s.start("cpus" to 1)
        assertEquals(4096, s.memoryMb)
        assertFalse(s.network)
        assertEquals(1, s.cpus)
    }

    @Test
    fun cpusOtherThanOneMeansOnePerCore() {
        val s = settings()
        s.cpus = 1
        s.start("cpus" to 2)
        assertEquals(0, s.cpus)
    }

    @Test
    fun memoryOutsideItsRangeIsIgnored() {
        val s = settings()
        s.memoryMb = 4096
        s.start("memoryMb" to 256)
        assertEquals(4096, s.memoryMb)
        s.start("memoryMb" to 1024)
        assertEquals(1024, s.memoryMb)
    }

    @Test
    fun aDebugOnlyKnobIsIgnoredInRelease() {
        val release = settings(debug = false)
        release.start("audio" to true)
        assertFalse(release.audio)
        assertFalse(settings().audio)
    }

    @Test
    fun tabsRunOnGhosttyUnlessTheKnobSaysOtherwiseInDebugAndRelease() {
        assertEquals("ghostty", settings()[KnobRegistry.terminalEngine])
        assertEquals("ghostty", settings(debug = false)[KnobRegistry.terminalEngine])
    }

    @Test
    fun aReleaseShowsTheTerminalEngineOutsideTheDeveloperSection() {
        val release = settings(debug = false)
        for (local in listOf(true, false)) {
            val row = KnobRegistry.rows.shown(local, release::visible).single { it.knob == KnobRegistry.terminalEngine }
            assertFalse(row.developer)
        }
    }

    @Test
    fun aReleaseKeepsTheEngineTheUserChose() {
        val release = settings(debug = false)
        release[KnobRegistry.terminalEngine] = "termux"
        assertEquals("termux", release[KnobRegistry.terminalEngine])
    }

    /** Guest output reaches a hardware decoder, so only a debug build offers it. */
    @Test
    fun perWindowVideoIsHiddenInARelease() {
        val all = KnobRegistry.all(listOf(Declares(listOf(KnobRegistry.guiVideoEncoding))))
        assertEquals("true", setKnob(settings(), all, "gui.videoEncoding", "true"))
        val release = settings(debug = false)
        assertFalse("gui.videoEncoding" in listed(release, all).keys)
        assertThrows(IllegalStateException::class.java) { setKnob(release, all, "gui.videoEncoding", "true") }
        assertFalse(release[KnobRegistry.guiVideoEncoding])
    }

    @Test
    fun aDebugOnlyKnobReadsItsDefaultInRelease() {
        settings().guestRam = false
        assertTrue(settings(debug = false).guestRam)
    }

    @Test
    fun theReleaseUrlComesOnlyWithSetup() {
        val s = settings()
        s.start("releaseUrl" to "http://192.168.1.5:8000/")
        assertEquals("", s.releaseUrl)
        KnobRegistry.applyExtras(knobs, s, s::visible, ControlActivity.ACTION_SETUP, mapOf("releaseUrl" to "http://192.168.1.5:8000/")::get)
        assertEquals("http://192.168.1.5:8000/", s.releaseUrl)
    }

    @Test
    fun aKnobsFlowFollowsItsValue() {
        val s = settings()
        val wake = s.flow(KnobRegistry.wakeLocks)
        assertTrue(wake.value)
        s.wakeLocks = false
        assertFalse(wake.value)
    }

    @Test
    fun aLegacyAgentLeavesNoFeaturesMapBehind() {
        val whenLegacy = Knob("legacy", KnobType.BOOL, false, Visibility.When { it.features == null }, KnobScope.LIVE, perGuest = true)
        val s = settings()
        s.agentSeen(mapOf("gui" to 1))
        assertFalse(s.visible(whenLegacy))
        s.agentSeen(null)
        assertTrue(s.visible(whenLegacy))
    }

    /** The clipboard's opt-in is the machine's own: another guest doesn't take it, and a switch goes to each one's own. */
    @Test
    fun theClipboardOptInIsTheMachinesOwn() {
        val optIn = optInKnob()
        val desk = remote("desk")
        val lab = remote("lab", host = "lab.lan")
        live = desk
        var shown = desk
        val s = Settings(::prefs, { shown }, KnobInputs(AppInfo("1.0", true), emptySet()))
        assertFalse(s[optIn])

        s[optIn] = true
        assertTrue(s[optIn])
        assertFalse("another machine", settings(lab)[optIn])
        shown = lab
        assertFalse(s[optIn])
        shown = desk
        assertTrue(s[optIn])
    }

    /**
     * A consent names both the record the settings show and the machine the app
     * is connected to: an edit of the saved record takes it at once, rather than
     * reaching the machine a stale connection still has.
     */
    @Test
    fun aConsentIsBothTheRecordShownAndTheMachineConnected() {
        val optIn = optInKnob()
        val desk = remote("desk")
        val elsewhere = desk.copy(host = "elsewhere.lan")
        live = desk
        settings(desk)[optIn] = true

        assertFalse("a saved record pointed elsewhere", settings(elsewhere)[optIn])

        // Granted while the two differ, it names the record the settings show, and holds once the app connects there.
        settings(elsewhere)[optIn] = true
        assertFalse("the machine it is still connected to", settings(elsewhere)[optIn])
        live = elsewhere
        assertTrue("the connection the edit makes", settings(elsewhere)[optIn])
    }

    /** What a consent names is the machine, part by part: a rename is the same one, and any other is another's. */
    @Test
    fun aConsentDoesNotFollowTheIdToAnotherMachine() {
        val optIn = optInKnob()
        val desk = remote("desk")
        live = desk
        settings(desk)[optIn] = true

        live = desk.copy(name = "Workstation")
        assertTrue("a rename", settings(desk)[optIn])
        live = desk.copy(host = "elsewhere.lan")
        assertFalse("another host", settings(desk)[optIn])
        live = desk.copy(user = "someone")
        assertFalse("another user", settings(desk)[optIn])
        live = desk.copy(port = 2222)
        assertFalse("another port", settings(desk)[optIn])
        live = desk.copy(socketPath = "/run/user/1000/other.sock")
        assertFalse("another socket", settings(desk)[optIn])
        live = desk.copy(hostKey = "SHA256:other")
        assertFalse("a re-pinned key", settings(desk)[optIn])
        live = desk.copy(hostKey = null)
        assertFalse("a key pinned freshly", settings(desk)[optIn])
    }

    /** Writing the consent tells the feature, whichever way the switch went, so what it kept for the machine goes. */
    @Test
    fun aWriteOfTheConsentTellsTheFeature() {
        val optIn = optInKnob()
        val desk = remote("desk")
        live = desk
        val s = settings(desk)

        s[optIn] = true
        assertEquals(1, writes)
        s[optIn] = false
        assertEquals(2, writes)
        s[optIn] = false
        assertEquals("a write that stores nothing new still forgets", 3, writes)

        val local = settings()
        local[optIn] = true
        assertEquals("a guest on the phone keeps no consent", 3, writes)
    }

    /** One stored value, its fields kept apart: two records whose text runs together are still two machines. */
    @Test
    fun aConsentKeepsTheMachinesFieldsApart() {
        val optIn = optInKnob()
        val any = remote("guest", host = "a@b", port = 22, user = "c")
        live = any
        settings(any)[optIn] = true

        assertTrue("the same machine", settings(any)[optIn])
        val runsTogether = any.copy(host = "b", user = "a@c")
        live = runsTogether
        assertFalse("a record whose text runs the other way", settings(runsTogether)[optIn])
    }

    /** The clipboard's switch is about what leaves the phone, so the dialog offers it for a machine off it only. */
    @Test
    fun theClipboardOptInIsOfferedOnlyForAMachineOffThePhone() {
        val optIn = optInKnob()
        val rows = listOf(KnobRow(KnobRegistry.memoryMb, "Memory", localOnly = true), KnobRow(optIn, "Clipboard", remoteOnly = true))

        assertEquals(listOf("clipboard.sync"), rows.shown(local = false) { true }.map { it.knob.id })
        assertEquals(listOf("memoryMb"), rows.shown(local = true) { true }.map { it.knob.id })
    }

    private fun listed(s: Settings, from: List<Knob<*>> = knobs): Map<String, JSONObject> {
        val list = JSONArray(knobsJson(s, from))
        return (0 until list.length()).map { list.getJSONObject(it) }.associateBy { it.getString("id") }
    }

    @Test
    fun theControlListingSaysWhatEachKnobIs() {
        val s = settings()
        s.memoryMb = 4096
        val memory = listed(s).getValue("memoryMb")
        assertEquals("int", memory.getString("type"))
        assertEquals("beforeBoot", memory.getString("scope"))
        assertEquals("always", memory.getString("visibility"))
        assertTrue(memory.getBoolean("perGuest"))
        assertEquals("2048", memory.getString("default"))
        assertEquals("4096", memory.getString("value"))
        assertEquals(512, memory.getInt("min"))
        assertEquals(65_536, memory.getInt("max"))
        val hashes = listed(s).getValue("guiHashes")
        assertEquals("bool", hashes.getString("type"))
        assertEquals("live", hashes.getString("scope"))
        assertEquals("debugOnly", hashes.getString("visibility"))
        assertFalse(hashes.has("min"))
    }

    @Test
    fun theControlListingLeavesOutWhatTheBuildHides() {
        val ids = listed(settings(debug = false)).keys
        assertTrue("memoryMb" in ids)
        assertFalse("audio" in ids)
    }

    @Test
    fun aControlValueRoundTrips() {
        val s = settings()
        assertEquals("true", setKnob(s, "audio", "true"))
        assertTrue(s.audio)
        assertEquals("true", listed(s).getValue("audio").getString("value"))
        assertEquals("4096", setKnob(s, "memoryMb", "4096"))
        assertEquals("http://10.0.2.2:8000", setKnob(s, "releaseUrl", "http://10.0.2.2:8000"))
        assertEquals("", setKnob(s, "releaseUrl", ""))
    }

    /** A knob's extra has its own form, which a control value doesn't go through. */
    @Test
    fun aControlValueIsTheKnobsNotItsExtras() {
        val s = settings()
        assertEquals("0", setKnob(s, "cpus", "0"))
        assertEquals(0, s.cpus)
    }

    @Test
    fun aRefusedControlValueStoresNothing() {
        for ((id, text) in listOf("memoryMb" to "100", "memoryMb" to "many", "audio" to "yes", "cpus" to "2", "nope" to "1")) {
            val s = settings()
            val before = s.memoryMb to s.cpus
            assertThrows("$id=$text", IllegalStateException::class.java) { setKnob(s, id, text) }
            assertEquals(before, s.memoryMb to s.cpus)
            assertFalse(s.audio)
        }
    }

    @Test
    fun aHiddenKnobRefusesAControlValue() {
        val s = settings(debug = false)
        assertThrows(IllegalStateException::class.java) { setKnob(s, "audio", "true") }
        assertEquals("1024", setKnob(s, "memoryMb", "1024"))
    }
}
