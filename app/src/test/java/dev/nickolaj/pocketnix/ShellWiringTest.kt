package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.core.requireFeature
import dev.nickolaj.pocketnix.gui.GuiFeature
import dev.nickolaj.pocketnix.gui.GuiSession
import dev.nickolaj.pocketnix.terminal.Pick
import dev.nickolaj.pocketnix.terminal.Tabs
import dev.nickolaj.pocketnix.terminal.TerminalFeature
import dev.nickolaj.pocketnix.ui.shell.By
import dev.nickolaj.pocketnix.ui.shell.StripEvent
import dev.nickolaj.pocketnix.ui.shell.Target
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The shell's setting in the real [Vm]: what it turns on, and what's left of it after. */
class ShellWiringTest {
    private val root = Files.createTempDirectory("shell-wiring").toFile()
    private val phone = RigAgent()
    private val rig = VmRig(root, phone.dialer)
    private val tabs: Tabs = rig.vm.features.requireFeature<TerminalFeature>().tabs
    private val session: GuiSession = rig.vm.features.requireFeature<GuiFeature>().session

    @After
    fun tearDown() {
        rig.close()
        phone.close()
        root.deleteRecursively()
    }

    private fun turn(on: Boolean) = rig.onMain { rig.vm.settings[KnobRegistry.shell] = on }

    @Test
    fun theSettingTurnsTheStripAndTheWindowsPlaceOnAndOff() {
        assertFalse(session.shell)
        assertEquals("", rig.vm.strip.strip.value.host)
        turn(on = true)
        rig.await("the strip") { rig.vm.strip.strip.value.host == "local" }
        rig.await("the windows' place") { session.shell }
        rig.onMain { rig.vm.strip.send(StripEvent.Go(Target.Launcher, By.USER)) }
        assertEquals("the launcher is no tab", Tabs.NO_TAB, tabs.selected.value)

        turn(on = false)
        rig.await("a selected tab") { tabs.selected.value == tabs.console.id }
        assertFalse(session.shell)
        assertEquals("", rig.vm.strip.strip.value.host)
    }

    @Test
    fun aWindowThatActivatesItselfIsTheGuestsPick() {
        rig.onMain { session.guestSelectTab(7) }
        assertEquals(Pick(1, null, 7, byGuest = true), tabs.picks.value)
        rig.onMain { session.selectTab(7) }
        assertTrue(tabs.picks.value?.byGuest == false)
    }
}
