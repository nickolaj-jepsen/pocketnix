package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.agent.FakeAgent
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.managed.ManagedPrefs
import dev.nickolaj.pocketnix.managed.Selections
import java.nio.file.Files
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the app keeps of the guest's last config for the VM's next start. */
class LastConfigTest {
    private val files = Files.createTempDirectory("last-config").toFile()
    private val closers = mutableListOf<AutoCloseable>()

    @After
    fun tearDown() {
        closers.asReversed().forEach { it.close() }
        files.deleteRecursively()
    }

    /** The app after a boot of a guest whose config is [config]. */
    private fun booted(config: JSONObject, before: (VmRig) -> Unit = {}): VmRig {
        val agent = FakeAgent { c ->
            if (c.hello.optString("stream") == Wire.STREAM_CONTROL) c.send(config.put("type", "config").put("hostname", "phone"))
            while (c.readJson() != null) Unit
        }
        closers += AutoCloseable { agent.close() }
        val rig = VmRig(files, agent.dialer)
        closers += rig
        before(rig)
        rig.boot()
        rig.await("the config") { rig.vm.control.config.value != null }
        return rig
    }

    private fun VmRig.nextStartHasGui() = onMain { vm.settings.vm().gui }

    @Test
    fun aGuestWithoutAGuiIsRemembered() {
        val rig = booted(JSONObject())
        rig.await("the config kept") { !rig.vm.settings.guestGui }
        assertFalse(rig.nextStartHasGui())
    }

    @Test
    fun aGuestThatTurnsItsGuiOnIsRemembered() {
        val rig = booted(JSONObject().put("gui", JSONObject().put("enable", true))) { it.vm.settings.guestGui = false }
        rig.await("the config kept") { rig.vm.settings.guestGui }
        assertTrue(rig.nextStartHasGui())
    }

    /** The base image has no GUI: the rebuild to the setup's selections brings it, and may take more than one boot. */
    @Test
    fun aManagedGuestStillToBeRebuiltWithAGuiCountsAsHavingOne() {
        val managed = JSONObject().put("managed", JSONObject().put("flake", "/etc/nixos"))
        val rig = booted(managed) { rig ->
            rig.vm.settings.guestGui = false
            ManagedPrefs(rig.context) { rig.vm.guests.value.first { it.id == GuestRecord.LOCAL_ID } }.run {
                selections = Selections("me", setOf(Wire.ServiceId.GUI.id))
                rebuildPending = true
            }
        }
        rig.await("the config kept") { rig.vm.settings.guestGui }
        assertTrue(rig.nextStartHasGui())
    }
}
