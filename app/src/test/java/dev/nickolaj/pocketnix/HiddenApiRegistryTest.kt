package dev.nickolaj.pocketnix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HiddenApiRegistryTest {
    private val engine = listOf("Landroid/system/virtualmachine/", "Landroid/system/virtualizationservice/")
    private val gui = listOf("Landroid/hardware/input/", "Landroid/view/InputDevice;")
    private val all = engine + gui

    @Test
    fun everyModulesPrefixesAreMerged() {
        assertEquals(all.toSet(), HiddenApiExemptions(listOf(engine, gui)) { true }.prefixes.toSet())
    }

    @Test
    fun everyApplyPassesTheFullList() {
        val calls = mutableListOf<List<String>>()
        val exemptions = HiddenApiExemptions(listOf(engine, gui)) {
            calls += it
            true
        }
        assertTrue(exemptions.apply())
        assertTrue(exemptions.apply())
        assertEquals(2, calls.size)
        for (c in calls) assertEquals(all.toSet(), c.toSet())
    }

    @Test
    fun theAppsListHasWhatEachModuleReflectsOn() {
        for (prefix in all) assertTrue(prefix, prefix in hiddenApis.prefixes)
    }

    @Test
    fun aFailingApplierIsReportedNotThrown() {
        assertFalse(HiddenApiExemptions(listOf(engine)) { error("refused") }.apply())
        assertFalse(HiddenApiExemptions(listOf(engine)) { false }.apply())
    }
}
