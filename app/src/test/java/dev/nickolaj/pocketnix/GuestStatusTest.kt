package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.gui.LaunchState
import dev.nickolaj.pocketnix.gui.cantStart
import dev.nickolaj.pocketnix.gui.launcherStatus
import dev.nickolaj.pocketnix.gui.noAppsHint
import dev.nickolaj.pocketnix.gui.splashStatus
import dev.nickolaj.pocketnix.service.notificationText
import dev.nickolaj.pocketnix.service.tileSubtitle
import dev.nickolaj.pocketnix.ui.statusText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What each status surface says of a guest the phone boots and of one it only connects to, in every phase. */
class GuestStatusTest {
    /** A word each surface has to use for a phase, where the two kinds of guest differ in it or it carries a reason. */
    private class Row(val phase: VmPhase, val local: Says, val remote: Says)

    private class Says(val status: String, val notification: String, val tile: String, val launcher: String, val splash: String)

    private fun all(word: String) = Says(word, word, word, word, word)

    private val table = listOf(
        Row(VmPhase.Stopped, Says("Stopped", "Stopped", "Stopped", "VM is off", "VM is stopped"), Says("Stopped", "Stopped", "Stopped", "Not connected. Tapping an app connects", "Not connected to this machine")),
        Row(VmPhase.Starting, Says("Starting", "Starting", "Starting", "VM is starting", "Starting the VM"), all("Connecting")),
        Row(VmPhase.Booting, Says("Booting", "Booting", "Booting", "VM is starting", "Starting the VM"), Says("Waiting for the agent", "Waiting for the agent", "Waiting for the agent", "Connecting", "Connecting")),
        Row(VmPhase.AgentLate, Says("no agent yet", "console tab", "No agent yet", "console tab", "console tab"), Says("reach the agent", "can't be reached", "No agent yet", "can't be reached", "can't be reached")),
        Row(VmPhase.Running("box"), Says("box", "box", "box", "box", "Foot"), Says("box", "box", "box", "box", "Foot")),
        Row(VmPhase.Refused("too old"), all("too old"), all("too old")),
        Row(VmPhase.Stopping, Says("Stopping", "Stopping", "Stopping", "VM is stopping", "VM is stopping"), Says("Stopping", "Stopping", "Stopping", "Disconnecting", "Disconnecting")),
        Row(VmPhase.Failed("no route"), Says("no route", "no route", "Failed", "VM failed: no route", "VM failed: no route"), Says("no route", "no route", "Failed", "no route", "no route"))
    )

    private fun surfaces(s: GuestStatus) = mapOf(
        "status line" to statusText(s),
        "notification" to notificationText(s),
        "tile" to tileSubtitle(s),
        "launcher" to launcherStatus(s, guiEnabled = true),
        "splash" to splashStatus("Foot", s, guiEnabled = true, guiReady = true, LaunchState.Pending).text
    )

    private fun check(phase: VmPhase, boots: Boolean, says: Says) {
        val want = mapOf("status line" to says.status, "notification" to says.notification, "tile" to says.tile, "launcher" to says.launcher, "splash" to says.splash)
        val got = surfaces(GuestStatus(phase, boots))
        for ((surface, word) in want) assertTrue("$surface in $phase, boots=$boots: ${got[surface]}", got.getValue(surface).contains(word))
    }

    @Test
    fun theTableHasEveryPhase() {
        assertEquals(VmPhase::class.java.phases(), table.map { it.phase.javaClass.simpleName }.toSet())
    }

    // Every phase is declared inside VmPhase.
    private fun Class<*>.phases() = declaredClasses.filter { VmPhase::class.java.isAssignableFrom(it) }.map { it.simpleName }.toSet()

    @Test
    fun everySurfaceSaysItsPhase() {
        for (row in table) {
            check(row.phase, boots = true, row.local)
            check(row.phase, boots = false, row.remote)
        }
    }

    @Test
    fun noSurfaceSpeaksOfAVmOrABootOnARemote() {
        val phonesOwn = Regex("\\bVM\\b|boot|console", RegexOption.IGNORE_CASE)
        for (row in table) {
            for ((surface, text) in surfaces(GuestStatus(row.phase, boots = false))) assertFalse("$surface in ${row.phase}: $text", phonesOwn.containsMatchIn(text))
        }
        for (text in listOf(noAppsHint(boots = false, "gui.enable"), cantStart(boots = false, listOf("remote.tcp")).text)) assertFalse(text, phonesOwn.containsMatchIn(text))
    }
}
