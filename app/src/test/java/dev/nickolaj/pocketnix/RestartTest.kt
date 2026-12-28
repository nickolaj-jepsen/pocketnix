package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.VmState
import java.io.IOException
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/** The ways to restart the phone's VM from its real [Vm]'s menu and banners: what asks first, and what waits. */
class RestartTest {
    private val files = Files.createTempDirectory("restart").toFile()

    @After
    fun tearDown() {
        files.deleteRecursively()
    }

    private fun VmRig.entry(id: String) = vm.ui.menuEntries.value.single { it.id == id }

    private fun VmRig.asked() = vm.ui.dialogs.value.map { it.id }

    /** The VM may be writing to its disk: a late agent can be a slow boot. */
    @Test
    fun theBootMenuAsksBeforeItStopsTheVmFromTheBannerAsFromTheMenu() {
        val noAgent = AgentDialer { throw IOException("no agent") }
        VmRig(files, noAgent, localLateMs = 20).use { rig ->
            rig.onMain { rig.vm.start() }
            rig.await("the late agent") { rig.vm.status.value.phase == VmPhase.AgentLate }
            rig.await("its banner") { rig.vm.ui.banners.value.any { it.id == BANNER_AGENT_LATE } }
            rig.onMain { rig.vm.ui.banners.value.single { it.id == BANNER_AGENT_LATE }.actions.single { it.label == "Boot menu" }.run() }
            rig.await("the banner's question") { rig.asked().size == 1 }
            val question = rig.asked()
            rig.onMain { rig.vm.ui.dialogs.value.single().dismiss() }
            rig.onMain { rig.entry(MENU_RESTART_BOOT_MENU).run() }
            rig.await("the menu's question") { rig.asked() == question }
            assertEquals(0, rig.local.forceStops)
            assertEquals(VmState.Running, rig.local.state.value)
        }
    }
}
