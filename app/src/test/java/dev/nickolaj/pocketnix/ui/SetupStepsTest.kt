package dev.nickolaj.pocketnix.ui

import dev.nickolaj.pocketnix.core.Requirement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the first screen makes of the requirements. */
class SetupStepsTest {
    private fun grant(id: String, granted: Boolean) = Requirement(id, granted, "grant $id", "Permission to run VMs", command = true)

    private val disk = Requirement("disk", false, "make a disk", "A NixOS disk")

    @Test
    fun theGrantsAreOneStepWithOneTextToCopy() {
        val steps = setupSteps(listOf(grant("a", false), grant("b", false), disk))
        assertEquals(listOf("Permission to run VMs", "A NixOS disk"), steps.map { it.title })
        assertEquals("grant a\ngrant b", steps.first().commands)
        assertEquals("", steps.last().commands)
    }

    @Test
    fun aStepWithAGrantLeftAsksForThatAlone() {
        val left = setupSteps(listOf(grant("a", true), grant("b", false))).single()
        assertEquals(false, left.done)
        assertEquals("grant b", left.commands)
        assertTrue(setupSteps(listOf(grant("a", true), grant("b", true))).single().done)
    }
}
