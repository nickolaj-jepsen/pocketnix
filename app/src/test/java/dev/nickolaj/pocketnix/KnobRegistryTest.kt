package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.core.AppInfo
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.KnobType
import dev.nickolaj.pocketnix.core.VisibilityContext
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

    private fun settings(debug: Boolean = true) = Settings(
        { name -> files.getOrPut(name) { MemoryPrefs() } },
        GuestRecord.Local("phone", "avf"),
        { VisibilityContext(AppInfo("1.0", debug), emptySet(), null) }
    )

    private fun Settings.start(vararg extras: Pair<String, Any>) = KnobRegistry.applyExtras(this, ::visible, null, mapOf(*extras)::get)

    @Test
    fun everyKnobOfTodayIsDeclared() {
        val ids = KnobRegistry.all.map { it.id }
        for (id in listOf("memoryMb", "cpus", "network", "audio", "guestRam", "tcpBackend", "tcpAddress", "releaseUrl", "guiHashes", "startOnBoot", "keepScreenOn", "textSize", "wakeLocks")) {
            assertTrue("$id is declared", id in ids)
        }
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
                "tcpBackend" to true,
                "tcpAddress" to "192.168.1.5:9200",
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
        assertTrue(s.tcpBackend)
        assertEquals("192.168.1.5:9200", s.tcpAddress)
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
        s.tcpBackend = true
        s.start("cpus" to 1)
        assertEquals(4096, s.memoryMb)
        assertFalse(s.network)
        assertTrue(s.tcpBackend)
        assertEquals(1, s.cpus)
    }

    @Test
    fun anEmptyTcpExtraTurnsTheTcpBackendOff() {
        val s = settings()
        s.start("tcp" to "192.168.1.5:9200")
        assertTrue(s.tcpBackend)
        assertEquals("192.168.1.5:9200", s.tcpAddress)
        s.start("tcp" to "")
        assertFalse(s.tcpBackend)
        assertEquals("192.168.1.5:9200", s.tcpAddress)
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
        release.start("audio" to true, "tcp" to "192.168.1.5:9200")
        assertFalse(release.audio)
        assertFalse(release.tcpBackend)
        val debug = settings()
        assertFalse(debug.audio)
        assertFalse(debug.tcpBackend)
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
        KnobRegistry.applyExtras(s, s::visible, ControlActivity.ACTION_SETUP, mapOf("releaseUrl" to "http://192.168.1.5:8000/")::get)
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

    private fun listed(s: Settings): Map<String, JSONObject> {
        val list = JSONArray(knobsJson(s))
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
        assertEquals("192.168.1.5:9200", setKnob(s, "tcpAddress", "192.168.1.5:9200"))
        assertEquals("", setKnob(s, "releaseUrl", ""))
    }

    /** A knob's extra has its own form, which a control value doesn't go through. */
    @Test
    fun aControlValueIsTheKnobsNotItsExtras() {
        val s = settings()
        assertEquals("true", setKnob(s, "tcpBackend", "true"))
        assertTrue(s.tcpBackend)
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
