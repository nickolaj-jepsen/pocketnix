package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.core.WindowKind
import dev.nickolaj.pocketnix.core.requireFeature
import dev.nickolaj.pocketnix.gui.GuiFeature
import dev.nickolaj.pocketnix.gui.GuiSession
import dev.nickolaj.pocketnix.terminal.Pick
import dev.nickolaj.pocketnix.terminal.Tabs
import dev.nickolaj.pocketnix.terminal.TerminalFeature
import dev.nickolaj.pocketnix.ui.shell.Focus
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The shell's strip in the real [Vm], and the tabs it moves. */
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

    @Test
    fun theStripStartsAtTheLauncherWhichIsNoTab() {
        rig.await("the strip") { rig.vm.strip.strip.value.host == "local" }
        assertEquals(Focus.Launcher, rig.vm.strip.strip.value.focus)
        assertEquals(Tabs.NO_TAB, tabs.selected.value)
    }

    /** What the launcher's button and the banner of a VM that failed do. */
    @Test
    fun theConsoleOpensWhileTheVmIsOff() {
        rig.onMain { rig.vm.appUi.showConsole() }
        rig.await("the console in front") { rig.vm.strip.strip.value.focusedKey?.kind == WindowKind.CONSOLE }
        assertEquals(tabs.console.id, tabs.selected.value)
    }

    @Test
    fun aWindowThatActivatesItselfIsTheGuestsPick() {
        rig.onMain { session.guestSelectWindow(7) }
        assertEquals(Pick(1, null, 7, byGuest = true), tabs.picks.value)
        rig.onMain { session.selectWindow(7) }
        assertTrue(tabs.picks.value?.byGuest == false)
    }
}
