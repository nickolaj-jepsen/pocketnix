package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.KnobValues
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Switching guests with the local VM up: two agents, a real host and terminal. */
class GuestSwitchTest {
    private val files = Files.createTempDirectory("guest-switch").toFile()
    private val phone = RigAgent()
    private val desk = RigAgent()
    private val rig = GuestRig(files, phone.dialer)

    @After
    fun tearDown() {
        rig.close()
        phone.close()
        desk.close()
        files.deleteRecursively()
    }

    /** The local VM up, its first tab open. */
    private fun bootLocal() {
        rig.onHost { rig.active.start() }
        rig.await("the local guest's first tab") { phone.tabsOpened.get() == 1 && rig.terminal.tabs.all().any { it.agentId.isNotEmpty() } }
    }

    private fun toDesk() = rig.onHost { rig.active.tcpExtra("127.0.0.1:${desk.port}") }

    @Test
    fun switchingClosesTabsKeepsTheLocalEngineAndReattachesTheFeatures() {
        bootLocal()
        val oldTab = rig.ptyTabs().single()

        toDesk()

        rig.await("the local guest's tab ending") { phone.tabsEnded.get() == 1 }
        rig.await("a tab on the remote") { desk.tabsOpened.get() == 1 }
        assertFalse("the old tab isn't in the strip", oldTab in rig.ptyTabs())
        assertEquals(dev.nickolaj.pocketnix.core.VmState.Running, rig.local.state.value)
        assertEquals("the local VM wasn't stopped", 0, rig.local.forceStops)
        assertFalse("nor powered off", "poweroff" in phone.asked)
        assertEquals(listOf(GuestRecord.LOCAL_ID, rig.store.active.value.id), rig.attaches.attachedTo.toList())
        assertTrue("the detach ended the guest's windows", rig.attaches.detaches.contains(true))

        val deskTab = rig.ptyTabs().single()
        val deskEngine = rig.active.engine.value
        rig.onHost { rig.active.activate(GuestRecord.LOCAL_ID) }

        rig.await("the remote's tab ending") { desk.tabsEnded.get() == 1 }
        rig.await("a new session on the local guest, at once") { phone.tabsOpened.get() == 2 }
        assertNotSame(deskTab, rig.ptyTabs().single())
        assertEquals(dev.nickolaj.pocketnix.core.VmState.Running, rig.local.state.value)
        assertEquals(3, rig.attaches.attachedTo.size)
        assertEquals(GuestRecord.LOCAL_ID, rig.attaches.attachedTo.last())
        assertEquals("the remote it left is disconnected", dev.nickolaj.pocketnix.core.VmState.Stopped, deskEngine.state.value)
    }

    @Test
    fun aSwitchToAStoppedLocalGuestDoesntBootIt() {
        toDesk()
        rig.await("a tab on the remote") { desk.tabsOpened.get() == 1 }
        rig.onHost { rig.active.activate(GuestRecord.LOCAL_ID) }
        rig.await("the remote's tab ending") { desk.tabsEnded.get() == 1 }
        assertEquals(dev.nickolaj.pocketnix.core.VmState.Stopped, rig.local.state.value)
        assertTrue(rig.ptyTabs().isEmpty())
    }

    @Test
    fun perGuestKnobsDifferBetweenGuests() {
        val s = rig.settings
        s.memoryMb = 4096
        s.wakeLocks = false
        val memory = s.flow(KnobRegistry.memoryMb)
        toDesk()

        assertEquals("a guest's own default", 2048, s.memoryMb)
        assertTrue(s.wakeLocks)
        rig.await("the flow following the switch") { memory.value == 2048 }
        s.memoryMb = 1024
        rig.await("the flow following the write") { memory.value == 1024 }
        val deskId = rig.store.active.value.id
        assertTrue("settings-$deskId" in rig.context.prefsNames)

        rig.onHost { rig.active.activate(GuestRecord.LOCAL_ID) }
        assertEquals(4096, s.memoryMb)
        assertFalse(s.wakeLocks)
        rig.await("the flow following the switch back") { memory.value == 4096 }

        rig.onHost { rig.active.activate(deskId) }
        assertEquals(1024, s.memoryMb)
    }

    @Test
    fun appWideKnobsStayAcrossGuests() {
        val s: KnobValues = rig.settings
        s[KnobRegistry.keepScreenOn] = true
        s[KnobRegistry.textSize] = 23
        s[KnobRegistry.releaseUrl] = "http://10.0.2.2:8000"
        s[KnobRegistry.guiHashes] = true
        s[KnobRegistry.startOnBoot] = true
        rig.settings.limiterKillSeen = 1234
        toDesk()

        assertTrue(s[KnobRegistry.keepScreenOn])
        assertEquals(23, s[KnobRegistry.textSize])
        assertEquals("http://10.0.2.2:8000", s[KnobRegistry.releaseUrl])
        assertTrue(s[KnobRegistry.guiHashes])
        assertTrue(s[KnobRegistry.startOnBoot])
        assertEquals("the kill is this process's", 1234, rig.settings.limiterKillSeen)

        s[KnobRegistry.textSize] = 30
        rig.onHost { rig.active.activate(GuestRecord.LOCAL_ID) }
        assertEquals(30, s[KnobRegistry.textSize])
    }

    /** The VM dies with the process and reboots by itself: behind a remote it still reads its own settings. */
    @Test
    fun theLocalVmReadsItsOwnSettingsBehindARemote() {
        rig.settings.memoryMb = 4096
        rig.settings.guestGpu = true
        rig.settings.guestGui = false
        bootLocal()
        toDesk()
        rig.settings.memoryMb = 1024
        rig.settings.guestGpu = false
        rig.settings.guestGui = true

        assertEquals(4096, rig.local.lastSettings().memoryMb)
        assertTrue(rig.local.lastSettings().gpu)
        assertFalse(rig.local.lastSettings().gui)
    }

    /** Until a config says otherwise the guest may have windows, which are slow without the app's RAM. */
    @Test
    fun aGuestNotSeenYetCountsAsHavingAGui() {
        assertTrue(rig.settings.vm().gui)
        rig.settings.guestGui = false
        assertFalse(rig.settings.vm().gui)
        rig.settings.forgetConfig()
        assertTrue("another disk's guest isn't seen yet", rig.settings.vm().gui)
    }

    @Test
    fun eachGuestKeepsItsTerminalColours() {
        val phoneColors = mapOf("background" to "#102030")
        rig.settings.terminalColors = phoneColors
        toDesk()
        assertEquals(null, rig.settings.terminalColors)
        rig.await("the default colours") { rig.terminal.themeLine().contains("source=default") }
        rig.onHost { rig.active.activate(GuestRecord.LOCAL_ID) }
        assertEquals(phoneColors, rig.settings.terminalColors)
        rig.await("the saved colours") { rig.terminal.themeLine().contains("background=#102030 source=saved") }
    }

    /** A remote's stop only disconnects: its tabs' streams end with it, and each tab stays, to reopen. */
    @Test
    fun aStopEndsTabsStreamsAndKeepsTheTabs() {
        toDesk()
        rig.await("a tab on the remote") { desk.tabsOpened.get() == 1 && rig.ptyTabs().isNotEmpty() }
        val tab = rig.ptyTabs().single()
        rig.onHost { rig.active.stop() }
        rig.await("the tab's stream ending") { desk.tabsEnded.get() == 1 }
        assertEquals(tab, rig.ptyTabs().single())
    }
}
