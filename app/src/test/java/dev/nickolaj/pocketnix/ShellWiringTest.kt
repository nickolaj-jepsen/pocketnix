package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.WindowKind
import dev.nickolaj.pocketnix.core.requireFeature
import dev.nickolaj.pocketnix.gui.GuiFeature
import dev.nickolaj.pocketnix.gui.GuiSession
import dev.nickolaj.pocketnix.terminal.Tabs
import dev.nickolaj.pocketnix.terminal.TerminalFeature
import dev.nickolaj.pocketnix.ui.shell.Focus
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The shell's strip in the real [Vm], and the focus requests it consumes. */
class ShellWiringTest {
    private val root = Files.createTempDirectory("shell-wiring").toFile()
    private val phone = RigAgent()
    private val rig = VmRig(root, phone.dialer)
    private val tabs: Tabs = rig.vm.features.requireFeature<TerminalFeature>().tabs
    private val gui: GuiFeature = rig.vm.features.requireFeature<GuiFeature>()
    private val session: GuiSession = gui.session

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
        assertEquals(Tabs.NO_TAB, tabs.focused.value)
    }

    /** What the launcher's button and the banner of a VM that failed do. */
    @Test
    fun theConsoleOpensWhileTheVmIsOff() {
        rig.onMain { rig.vm.appUi.showConsole() }
        rig.await("the console in front") { rig.vm.strip.strip.value.focusedKey?.kind == WindowKind.CONSOLE }
        assertEquals(tabs.console.id, tabs.focused.value)
    }

    @Test
    fun theGuiHearsWhichPageIsInFront() {
        rig.onMain { rig.vm.appUi.showConsole() }
        rig.await("the console in front") { gui.backends.front.value?.kind == WindowKind.CONSOLE }
        assertEquals(rig.vm.strip.strip.value.focusedKey, gui.backends.front.value)
    }

    @Test
    fun guiFocusRequestsCarryTheirKeyAndSender() {
        val key = WindowKey("local", WindowKind.WINDOW, "i-1/7")
        rig.onMain { session.requestFocus(key, true) }
        val guestReq = gui.ui!!.focusRequests.value
        assertEquals(key, guestReq?.key)
        assertTrue(guestReq?.byGuest == true)
        rig.onMain { session.requestFocus(key, false) }
        val userReq = gui.ui!!.focusRequests.value
        assertEquals(key, userReq?.key)
        assertFalse(userReq?.byGuest == true)
    }
}
