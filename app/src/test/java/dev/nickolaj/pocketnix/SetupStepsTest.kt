package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.core.Requirement
import org.junit.Assert.assertEquals
import org.junit.Test

class SetupStepsTest {
    private val feature = Requirement("avf.feature", true, "no AVF", "Virtualization on this phone")
    private val grant = Requirement("avf.grant.manage", false, "adb shell pm grant …", "Permission to run VMs", command = true)
    private val disk = Requirement("disk.image", false, "set one up", "A NixOS disk")

    @Test
    fun aLocalGuestShowsMetStepsBesideTheRest() {
        assertEquals(listOf("avf.feature", "avf.grant.manage", "disk.image"), setupSteps(listOf(feature, grant, disk), local = true, runnable = true).map { it.id })
    }

    @Test
    fun nothingLeftToDoIsNoSteps() {
        assertEquals(emptyList<Requirement>(), setupSteps(listOf(feature, grant.copy(satisfied = true)), local = true, runnable = true))
    }

    @Test
    fun aPhoneThatCantRunTheGuestHasNoSteps() {
        assertEquals(emptyList<Requirement>(), setupSteps(listOf(feature.copy(satisfied = false), grant), local = true, runnable = false))
    }

    @Test
    fun aRemoteHasNoSteps() {
        assertEquals(emptyList<Requirement>(), setupSteps(listOf(grant), local = false, runnable = true))
    }
}
