package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.core.KnobScope
import dev.nickolaj.pocketnix.core.KnobType
import dev.nickolaj.pocketnix.core.Visibility
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KnobTableTest {
    private val root = Files.createTempDirectory("knob-table").toFile()
    private val phone = RigAgent()
    private val rig = VmRig(root, phone.dialer)

    @After
    fun tearDown() {
        rig.close()
        phone.close()
        root.deleteRecursively()
    }

    private data class Column(
        val type: KnobType,
        val default: Any,
        val extra: String?,
        val visibility: Visibility,
        val scope: KnobScope,
        val perGuest: Boolean,
        val action: String? = null,
        val range: IntRange? = null
    )

    /** Contract C3's table, through the app's real list: stored prefs, the CLI and the settings dialog go by these. */
    @Test
    fun todaysKnobsAreTheTable() {
        val table = mapOf(
            "memoryMb" to Column(KnobType.INT, 2048, "memoryMb", Visibility.Always, KnobScope.BEFORE_BOOT, true, range = 512..65_536),
            "cpus" to Column(KnobType.INT, 0, "cpus", Visibility.Always, KnobScope.BEFORE_BOOT, true, range = 0..1),
            "network" to Column(KnobType.BOOL, true, "network", Visibility.Always, KnobScope.BEFORE_BOOT, true),
            "audio" to Column(KnobType.BOOL, false, "audio", Visibility.DebugOnly, KnobScope.BEFORE_BOOT, true),
            "guestRam" to Column(KnobType.BOOL, true, "guestRam", Visibility.DebugOnly, KnobScope.BEFORE_BOOT, true),
            "vmProcess" to Column(KnobType.BOOL, false, "vmProcess", Visibility.DebugOnly, KnobScope.BEFORE_BOOT, false),
            "releaseUrl" to Column(KnobType.STRING, "", "releaseUrl", Visibility.DebugOnly, KnobScope.LIVE, false, action = ControlActivity.ACTION_SETUP),
            "guiHashes" to Column(KnobType.BOOL, false, "guiHashes", Visibility.DebugOnly, KnobScope.LIVE, false),
            "gui.videoEncoding" to Column(KnobType.BOOL, false, "gui.videoEncoding", Visibility.DebugOnly, KnobScope.LIVE, false),
            "shell" to Column(KnobType.BOOL, false, "shell", Visibility.DebugOnly, KnobScope.LIVE, false),
            "shell.edges" to Column(KnobType.BOOL, true, "shell.edges", Visibility.DebugOnly, KnobScope.LIVE, false),
            "startOnBoot" to Column(KnobType.BOOL, false, null, Visibility.Always, KnobScope.LIVE, false),
            "keepScreenOn" to Column(KnobType.BOOL, false, null, Visibility.Always, KnobScope.LIVE, false),
            "textSize" to Column(KnobType.INT, 0, null, Visibility.Always, KnobScope.LIVE, false),
            "wakeLocks" to Column(KnobType.BOOL, true, null, Visibility.Always, KnobScope.LIVE, true),
            "clipboard.sync" to Column(KnobType.BOOL, false, "clipboard.sync", Visibility.Always, KnobScope.LIVE, true)
        )
        val knobs = rig.vm.knobs.associateBy { it.id }
        for ((id, column) in table) {
            val k = knobs[id]
            assertNotNull("$id is declared", k)
            assertEquals(id, column, Column(k!!.type, k.default, k.extra, k.visibility, k.scope, k.perGuest, k.action, k.range))
        }
    }

    /** The clipboard's switch is a machine's own: offered as a switch for a guest off the phone, and no other. */
    @Test
    fun theClipboardOptInIsASwitchForAMachineOffThePhone() {
        val row = rig.vm.settingsRows.single { it.knob.id == "clipboard.sync" }
        assertTrue(row.remoteOnly)
        assertFalse(row.localOnly)
        assertEquals(true to false, row.toggle)
        val id = "clipboard.sync"
        assertTrue(id in rig.vm.settingsRows.shown(local = false) { true }.map { it.knob.id })
        assertFalse(id in rig.vm.settingsRows.shown(local = true) { true }.map { it.knob.id })
    }
}
