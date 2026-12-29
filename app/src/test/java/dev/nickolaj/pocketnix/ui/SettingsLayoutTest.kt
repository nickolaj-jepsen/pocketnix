package dev.nickolaj.pocketnix.ui

import dev.nickolaj.pocketnix.KnobRegistry
import dev.nickolaj.pocketnix.KnobRow
import dev.nickolaj.pocketnix.SettingsSection
import dev.nickolaj.pocketnix.core.AppInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsLayoutTest {
    @Test
    fun aRowGoesByWhereItsKnobIsStoredUnlessItSaysOtherwise() {
        assertEquals(SettingsSection.HOST, KnobRow(KnobRegistry.memoryMb, "Memory").section)
        assertEquals(SettingsSection.APP, KnobRow(KnobRegistry.startOnBoot, "Start").section)
        assertEquals(SettingsSection.HOST, KnobRow(KnobRegistry.startOnBoot, "Start", section = SettingsSection.HOST).section)
    }

    /** Only while a VM runs is there something the change waits for, and a live knob never waits. */
    @Test
    fun aRowThatWaitsForABootSaysSoWhileTheVmIsUp() {
        val memory = KnobRow(KnobRegistry.memoryMb, "Memory")
        assertNotNull(rowDetail(memory, up = true))
        assertNull(rowDetail(memory, up = false))
        assertNull(rowDetail(KnobRow(KnobRegistry.startOnBoot, "Start"), up = true))
        assertEquals("why", rowDetail(KnobRow(KnobRegistry.wakeLocks, "Wake", detail = "why"), up = true))
    }

    /** A guest that reboots does so under the engine and in the process it has. */
    @Test
    fun whatPicksTheVmsEngineWaitsForMoreThanAReboot() {
        val rows = KnobRegistry.rows.filter { it.knob === KnobRegistry.forceNoAvf || it.knob === KnobRegistry.vmProcess }
        assertEquals(2, rows.size)
        for (row in rows) {
            assertFalse(row.label, "reboot" in rowDetail(row, up = true)!!)
            assertNull(row.label, rowDetail(row, up = false))
        }
        assertTrue("reboot" in rowDetail(KnobRow(KnobRegistry.memoryMb, "Memory"), up = true)!!)
    }

    @Test
    fun theMemorySliderEndsAtThePhonesRam() {
        // A Pixel 8 Pro reports 11,202 MiB.
        assertEquals(512..11_008, memorySliderRange(512..65_536, 11_202, 2048))
    }

    @Test
    fun theMemorySliderKeepsAValueAboveThePhonesRam() {
        assertEquals(512..12_000, memorySliderRange(512..65_536, 11_202, 12_000))
    }

    @Test
    fun withoutThePhonesRamTheSliderTakesTheKnobsRange() {
        assertEquals(512..65_536, memorySliderRange(512..65_536, null, 2048))
    }

    @Test
    fun theSliderSnapsToStepsFromItsStart() {
        assertEquals(2048, snapMemory(2100f, 512..11_008))
        assertEquals(2304, snapMemory(2200f, 512..11_008))
        assertEquals(512, snapMemory(100f, 512..11_008))
        assertEquals(11_008, snapMemory(99_999f, 512..11_008))
    }

    @Test
    fun aChoiceSaysItsLabelOrItsValue() {
        assertEquals("AVF", choiceLabel("avf", mapOf("avf" to "AVF")))
        assertEquals("Wayland", choiceLabel("wayland", emptyMap()))
    }

    @Test
    fun theNotificationsRowSaysWhatTurningThemOffCosts() {
        assertTrue("VM" in notificationsDetail(on = true, vmUp = true)!!)
        assertNull(notificationsDetail(on = true, vmUp = false))
        assertTrue("lost" in notificationsDetail(on = false, vmUp = true)!!)
    }

    @Test
    fun aboutNamesADebugBuild() {
        assertEquals("Version 1.2.3", versionLine(AppInfo("1.2.3", debug = false)))
        assertEquals("Version 1.2.3, a debug build", versionLine(AppInfo("1.2.3", debug = true)))
    }
}
