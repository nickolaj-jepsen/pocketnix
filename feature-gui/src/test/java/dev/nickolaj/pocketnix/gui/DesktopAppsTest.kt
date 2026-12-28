package dev.nickolaj.pocketnix.gui

import dev.nickolaj.pocketnix.agent.GuestConfig
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DesktopAppsTest {
    private fun config(gui: Boolean, managed: Boolean = true) = GuestConfig.parse(
        JSONObject().put("gui", JSONObject().put("enable", gui)).apply { if (managed) put("managed", JSONObject().put("flake", "/etc/nixos")) }
    )

    @Test
    fun theAppsSwitchIsAllThereIsBeforeAConfig() {
        for (choice in DesktopApps.entries) assertEquals(choice, desktopApps(null, choice))
        assertNull(desktopApps(null, null))
    }

    @Test
    fun theConfigSaysWhatTheVmHasUntilARebuildChangesThat() {
        assertEquals(DesktopApps.ON, desktopApps(config(gui = true), null))
        assertEquals("what is to go is still there", DesktopApps.ON, desktopApps(config(gui = true), DesktopApps.OFF))
        assertEquals(DesktopApps.OFF, desktopApps(config(gui = false), DesktopApps.OFF))
        assertEquals("a first boot", DesktopApps.COMING, desktopApps(config(gui = false), DesktopApps.COMING))
    }

    /** Its owner put a flake of their own in the place of the app's. */
    @Test
    fun theSwitchSaysNothingOfAVmTheAppNoLongerLooksAfter() {
        assertEquals(DesktopApps.OFF, desktopApps(config(gui = false, managed = false), DesktopApps.COMING))
    }
}
