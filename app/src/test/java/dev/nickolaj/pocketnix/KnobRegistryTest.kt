package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.AppInfo
import dev.nickolaj.pocketnix.core.Feature
import dev.nickolaj.pocketnix.core.FeatureHost
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.Knob
import dev.nickolaj.pocketnix.core.KnobScope
import dev.nickolaj.pocketnix.core.KnobStorage
import dev.nickolaj.pocketnix.core.KnobType
import dev.nickolaj.pocketnix.core.Visibility
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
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

        override fun writeNow(key: String, value: String): Boolean {
            saved[key] = value
            return true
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

    /** A feature that declares [knobs], as the app's do. */
    private class Declares(override val knobs: List<Knob<*>>) : Feature {
        override val id = "declares"

        override fun attach(host: FeatureHost, scope: CoroutineScope) {}

        override fun detach(closeWindows: Boolean) {}
    }

    private val knobs = KnobRegistry.all(listOf(Declares(listOf(KnobRegistry.audio, KnobRegistry.releaseUrl, KnobRegistry.guiHashes, KnobRegistry.keepScreenOn, KnobRegistry.textSize))))

    private fun Settings.start(vararg extras: Pair<String, Any>) = KnobRegistry.applyExtras(knobs, this, ::visible, null, mapOf(*extras)::get)

    private fun setKnob(s: Settings, id: String, text: String) = setKnob(s, knobs, id, text)

    /** A release's rows at [place], by their knobs' ids. */
    private fun shown(place: SettingsPlace): Map<String, KnobRow<*>> {
        val release = settings(debug = false).apply { agentSeen(place.features) }
        return KnobRegistry.rows.shown(place, release::visible).associateBy { it.knob.id }
    }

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
    fun aReleaseShowsTheTerminalEngineUnderAdvanced() {
        for (local in listOf(true, false)) assertEquals(SettingsSection.ADVANCED, shown(SettingsPlace(local)).getValue("terminal.engine").section)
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
    fun theSwipeFromTheSidesIsOfferedWhereBackIsAButton() {
        assertEquals(SettingsSection.APP, shown(SettingsPlace(local = true)).getValue("shell.edges").section)
        assertFalse("shell.edges" in shown(SettingsPlace(local = true, backGesture = true)))
    }

    @Test
    fun whatIsTheVmsShowsWhereThePhoneCanRunOne() {
        fun ofTheVm(place: SettingsPlace) = shown(place).filterValues { it.section == SettingsSection.HOST }.keys
        assertEquals(setOf("memoryMb", "startOnBoot", "wakeLocks", "cpus", "network"), ofTheVm(SettingsPlace(local = true, allCores = true)))
        assertEquals("its engine gives it one core", setOf("memoryMb", "startOnBoot", "wakeLocks", "network"), ofTheVm(SettingsPlace(local = true, allCores = false)))
        assertEquals("a machine's", emptySet<String>(), ofTheVm(SettingsPlace(local = false)))
        assertEquals("no VM here", emptySet<String>(), ofTheVm(SettingsPlace(local = true, runsVms = false)))
    }

    /** The knob itself takes a value before the features are known: see [KnobRegistry.guiBackend]. */
    @Test
    fun howDesktopAppsShowIsAskedOnlyOfAHostKnownToOfferBoth() {
        val both = mapOf(Wire.FEATURE_GUI to 2, Wire.FEATURE_VIDEO to 1)
        for (local in listOf(true, false)) {
            assertTrue("gui.backend" in shown(SettingsPlace(local, both)))
            assertFalse("gui.backend" in shown(SettingsPlace(local, mapOf(Wire.FEATURE_GUI to 2))))
            assertFalse("gui.backend" in shown(SettingsPlace(local, features = null)))
        }
        assertEquals("video", setKnob(settings(), listOf(KnobRegistry.guiBackend), "gui.backend", "video"))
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

    private val desk = GuestRecord.Remote("desk", "Desk", GuestRecord.Transport.SSH, "desk.lan", 22, "me", "", null)
    private val lab = desk.copy(id = "lab", name = "Lab")

    /** What a follower of [knob]'s flow is given: its value, then each one while [change] runs. */
    private fun <T : Any> Settings.followed(knob: Knob<T>, change: () -> Unit): List<T> {
        val given = ArrayList<T>()
        val scope = CoroutineScope(Dispatchers.Unconfined)
        scope.launch { flow(knob).collect { given += it } }
        change()
        scope.cancel()
        return given
    }

    @Test
    fun aHostsKnobReachesWhatFollowsItThroughAnotherInstance() {
        val app = settings()
        assertEquals(listOf(true, false), app.of(desk).followed(KnobRegistry.wakeLocks) { app.of(desk).wakeLocks = false })
    }

    @Test
    fun aHostsKnobIsNewsToNoOtherHost() {
        val app = settings()
        val onLab = app.of(lab).followed(KnobRegistry.wakeLocks) {
            assertEquals(listOf(true), app.followed(KnobRegistry.wakeLocks) { app.of(desk).wakeLocks = false })
        }
        assertEquals(listOf(true), onLab)
    }

    @Test
    fun anAppWideKnobReachesEveryHostWhicheverInstanceWroteIt() {
        val app = settings()
        assertEquals(listOf(false, true), app.of(desk).followed(KnobRegistry.keepScreenOn) { app.keepScreenOn = true })
        assertEquals(listOf(true, false), app.followed(KnobRegistry.keepScreenOn) { app.of(desk).keepScreenOn = false })
    }

    /** As the clipboard's consent: each host's session makes a knob of its own over the same store. */
    @Test
    fun aKnobWithItsOwnStorageReachesTheHostItWasWrittenFor() {
        val granted = HashSet<String>()

        fun consent() = Knob(
            "consent",
            KnobType.BOOL,
            false,
            Visibility.Always,
            KnobScope.LIVE,
            perGuest = true,
            storage = object : KnobStorage<Boolean> {
                override fun read(guest: GuestRecord) = guest.id in granted

                override fun write(guest: GuestRecord, value: Boolean) {
                    if (value) granted += guest.id else granted -= guest.id
                }
            }
        )
        val app = settings()
        val onLab = app.of(lab).followed(consent()) {
            assertEquals(listOf(false, true), app.of(desk).followed(consent()) { app.of(desk)[consent()] = true })
        }
        assertEquals(listOf(false), onLab)
    }

    @Test
    fun anAgentsFeaturesReachWhatFollowsItsHostThroughAnotherInstance() {
        val needsGui = Knob("needsGui", KnobType.STRING, "default", Visibility.When { it.features?.containsKey("gui") == true }, KnobScope.LIVE, perGuest = true)
        val app = settings()
        app.of(desk)[needsGui] = "stored"
        assertEquals(listOf("default", "stored"), app.of(desk).followed(needsGui) { app.of(desk).agentSeen(mapOf("gui" to 1)) })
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
