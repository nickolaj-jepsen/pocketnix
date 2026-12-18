package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.LimiterKills.Exit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LimiterKillsTest {
    private val kill = Exit(100, "MemoryLimiter:AnonSwap")
    private val update = Exit(200, "stop dev.nickolaj.pocketnix due to killDueToPackageUpdate")

    private fun newest(exits: List<Exit>, seenUntil: Long) = LimiterKills.newest(exits, seenUntil) { true }

    @Test
    fun aKillIsFoundAmongOtherExits() {
        assertEquals(kill, newest(listOf(update, kill, Exit(50, null)), 0))
    }

    @Test
    fun aSeenKillIsntToldAgain() {
        assertNull(newest(listOf(kill), 100))
    }

    @Test
    fun theNewestOfSeveralIsTold() {
        val later = Exit(300, "MemoryLimiter:AnonSwap")
        assertEquals(later, newest(listOf(kill, later), 0))
    }

    @Test
    fun otherExitsArentKills() {
        assertNull(newest(listOf(update, Exit(1, null)), 0))
    }

    /** With the VM in a process of its own, the app's end isn't the VM's. */
    @Test
    fun aKillOfTheAppAloneIsntTheVms() {
        val app = kill.copy(timestamp = 300, process = "dev.nickolaj.pocketnix.debug")
        val vm = kill.copy(process = "dev.nickolaj.pocketnix.debug:vm")
        assertEquals(vm, LimiterKills.newest(listOf(app, vm), 0, ::isVmProcess))
        assertNull(LimiterKills.newest(listOf(app, kill), 0, ::isVmProcess))
        assertEquals(app, newest(listOf(app, vm), 0))
    }
}
