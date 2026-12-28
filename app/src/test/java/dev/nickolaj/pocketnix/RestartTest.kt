package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.agent.FakeAgent
import dev.nickolaj.pocketnix.agent.FakeConn
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.VmState
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.json.JSONObject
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

    // The menu follows the VM a moment later.
    private fun VmRig.entry(id: String) = vm.ui.menuEntries.value.singleOrNull { it.id == id }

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
            rig.await("the menu's way") { rig.entry(MENU_RESTART_BOOT_MENU) != null }
            rig.onMain { rig.entry(MENU_RESTART_BOOT_MENU)!!.run() }
            rig.await("the menu's question") { rig.asked() == question }
            assertEquals(0, rig.local.forceStops)
            assertEquals(VmState.Running, rig.local.state.value)
        }
    }

    /** It would cut off a switch, which the agent then can't finish. */
    @Test
    fun aRebootWaitsForAnUpdateUnderWay() {
        val control = CompletableFuture<FakeConn>()
        val agent = FakeAgent { c ->
            if (c.hello.optString("stream") == Wire.STREAM_CONTROL) {
                control.complete(c)
                while (c.readJson() != null) Unit
            }
        }
        fun updates(state: String) = control.get(10, TimeUnit.SECONDS).send(JSONObject().put("type", Wire.TYPE_UPDATES).put("state", state))
        agent.use {
            VmRig(files, agent.dialer).use { rig ->
                rig.boot()
                rig.await("the reboot of an idle guest") { rig.entry(MENU_REBOOT)?.enabled == true }
                updates("switching")
                rig.await("the switch") { rig.entry(MENU_REBOOT)?.enabled == false }
                // Lost with the reboot, and nothing with it: a check can hang for hours on a build host that went away.
                for (harmless in listOf("checking", "fetching")) {
                    updates(harmless)
                    rig.await("the state $harmless") { rig.vm.control.updates.value?.state == harmless && rig.entry(MENU_REBOOT)?.enabled == true }
                    updates("installing")
                    rig.await("the packages") { rig.entry(MENU_REBOOT)?.enabled == false }
                }
                updates("idle")
                rig.await("its end") { rig.entry(MENU_REBOOT)?.enabled == true }
            }
        }
    }
}
