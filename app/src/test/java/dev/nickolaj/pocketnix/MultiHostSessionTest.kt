package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.agent.FakeAgent
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.GuestStore
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.core.requireFeature
import dev.nickolaj.pocketnix.files.ClipboardFeature
import dev.nickolaj.pocketnix.forward.ForwardFeature
import dev.nickolaj.pocketnix.managed.BANNER_UPDATES
import dev.nickolaj.pocketnix.managed.ManagedFeature
import dev.nickolaj.pocketnix.terminal.Tab
import dev.nickolaj.pocketnix.terminal.TerminalFeature
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import kotlin.random.Random
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Concurrent multi-host sessions in the real [Vm]: local and remotes staying warm side by side. */
class MultiHostSessionTest {
    private val files = Files.createTempDirectory("multi-host").toFile()
    private val phone = RigAgent()
    private val desk = RigAgent()
    private val lab = RigAgent()
    private val rig = VmRig(files, phone.dialer)

    @After
    fun tearDown() {
        rig.close()
        phone.close()
        desk.close()
        lab.close()
        files.deleteRecursively()
    }

    private fun ptyTabs(guestId: String): List<Tab> = rig.vm.featureOf(guestId, TerminalFeature::class)!!.tabs.all().filter { it.kind is Tab.Kind.Pty }

    @Test
    fun switchingKeepsBothLocalAndRemoteSessionsAndTabsWarm() {
        rig.vm.features.requireFeature<TerminalFeature>().tabs.alerts = null
        rig.boot()
        rig.await("local first tab") { phone.tabsOpened.get() == 1 && ptyTabs(GuestRecord.LOCAL_ID).any { it.agentId.isNotEmpty() } }
        val localTab = ptyTabs(GuestRecord.LOCAL_ID).single()

        rig.onMain { rig.vm.tcpExtra("127.0.0.1:${desk.port}") }
        val deskId = rig.onMain { rig.vm.active.guest.value.id }
        rig.vm.featureOf(deskId, TerminalFeature::class)!!.tabs.alerts = null
        rig.awaitUp()
        rig.await("remote first tab") { desk.tabsOpened.get() == 1 && ptyTabs(deskId).any { it.agentId.isNotEmpty() } }
        val deskTab = ptyTabs(deskId).single()

        assertEquals("local tab stayed open", 0, phone.tabsEnded.get())
        assertEquals("both guests connected", setOf(GuestRecord.LOCAL_ID, deskId), rig.onMain { rig.vm.connectedGuests().map { it.id }.toSet() })

        // Switch back to local: neither host tears down its tabs.
        rig.onMain { rig.vm.activate(GuestRecord.LOCAL_ID) }
        assertEquals("remote tab stayed open", 0, desk.tabsEnded.get())
        assertSame("local tab preserved without reconnect", localTab, rig.onMain { ptyTabs(GuestRecord.LOCAL_ID).single() })

        // Switch back to desk: same warm remote tab is immediately there.
        rig.onMain { rig.vm.activate(deskId) }
        assertSame("remote tab preserved without reconnect", deskTab, rig.onMain { ptyTabs(deskId).single() })
        assertEquals("no redundant tab opens on local", 1, phone.tabsOpened.get())
        assertEquals("no redundant tab opens on remote", 1, desk.tabsOpened.get())
    }

    @Test
    fun disconnectingOneRemoteLeavesOtherConnectedRemoteIntact() {
        rig.onMain { rig.vm.tcpExtra("127.0.0.1:${desk.port}") }
        val deskId = rig.onMain { rig.vm.active.guest.value.id }
        rig.vm.featureOf(deskId, TerminalFeature::class)!!.tabs.alerts = null
        rig.awaitUp()
        rig.await("desk tab") { desk.tabsOpened.get() == 1 }

        rig.onMain { rig.vm.tcpExtra("127.0.0.1:${lab.port}") }
        val labId = rig.onMain { rig.vm.active.guest.value.id }
        rig.vm.featureOf(labId, TerminalFeature::class)!!.tabs.alerts = null
        rig.awaitUp()
        rig.await("lab tab") { lab.tabsOpened.get() == 1 }

        assertEquals(setOf(deskId, labId), rig.onMain { rig.vm.connectedGuests().map { it.id }.toSet() })

        // Disconnect background remote desk while lab stays focused and connected.
        rig.onMain { rig.vm.stopGuest(deskId) }
        rig.await("desk disconnected") { deskId !in rig.vm.active.upGuests.value }
        assertEquals(listOf(labId), rig.onMain { rig.vm.connectedGuests().map { it.id } })
        assertEquals("lab stayed connected", 0, lab.tabsEnded.get())
        assertEquals(labId, rig.onMain { rig.vm.active.guest.value.id })
    }

    /** As after Android ended the app's process: the first connection is made while the app starts. */
    @Test
    fun theMachineInFrontAsTheAppStartsIsAmongTheConnected() {
        val again = Files.createTempDirectory("machine-in-front").toFile()
        val deskId = GuestStore(again, "avf").run { tcp("127.0.0.1:${desk.port}")!!.id.also(::activate) }
        VmRig(again, phone.dialer, immediate = true).use { started ->
            started.onMain { started.vm.start() }
            started.awaitUp()
            assertEquals(listOf(deskId), started.onMain { started.vm.connectedGuests().map { it.id } })

            started.onMain { started.vm.stop() }
            started.await("its end is seen too") { started.vm.connectedGuests().isEmpty() }
        }
        again.deleteRecursively()
    }

    @Test
    fun lookingAtAMachineDoesNotConnectIt() {
        rig.boot()
        rig.onMain { rig.vm.tcpExtra("127.0.0.1:${desk.port}") }
        val deskId = rig.onMain { rig.vm.active.guest.value.id }
        rig.awaitUp()
        rig.onMain { rig.vm.activate(GuestRecord.LOCAL_ID) }
        rig.onMain { rig.vm.stopGuest(deskId) }
        rig.await("desk disconnected") { deskId !in rig.vm.active.upGuests.value }

        assertTrue(rig.onMain { rig.vm.activate(deskId, connect = false) })
        assertEquals(deskId, rig.onMain { rig.vm.currentSession.value.id })
        assertFalse(rig.onMain { rig.vm.engine.value.state.value.up() })

        rig.onMain { rig.vm.startGuest(deskId) }
        rig.awaitUp()
        assertTrue(rig.onMain { deskId in rig.vm.connectedGuests().map { it.id } })
    }

    @Test
    fun workspacesReflectLiveConnectionStateAndFocus() {
        rig.boot()
        rig.onMain { rig.vm.tcpExtra("127.0.0.1:${desk.port}") }
        val deskId = rig.onMain { rig.vm.active.guest.value.id }
        rig.awaitUp()
        rig.await("workspaces updated") {
            val ws = rig.vm.workspaces.value
            ws.size == 2 && ws.all { it.connected } && ws.first { it.id == deskId }.focused && !ws.first { it.id == GuestRecord.LOCAL_ID }.focused
        }
    }

    @Test
    fun unfocusedHostClipboardDoesNotReadAndroidClipboard() {
        rig.boot()
        val localClipboard = rig.vm.featureOf(GuestRecord.LOCAL_ID, ClipboardFeature::class)!!
        var readLocalWhileFocused = false
        rig.onMain {
            localClipboard.focused {
                readLocalWhileFocused = true
                null
            }
        }
        assertTrue(readLocalWhileFocused)

        // Switch focus to remote: local clipboard is now backgrounded and must not read Android's clipboard.
        rig.onMain { rig.vm.tcpExtra("127.0.0.1:${desk.port}") }
        rig.awaitUp()
        var readLocalWhileBackground = false
        rig.onMain {
            localClipboard.focused {
                readLocalWhileBackground = true
                null
            }
        }
        assertFalse(readLocalWhileBackground)
    }

    @Test
    fun whatTheVmFailedAtShowsWithAMachineInFront() {
        FakeAgent { c ->
            if (c.hello.optString("stream") != Wire.STREAM_CONTROL) return@FakeAgent
            c.send(JSONObject().put("type", Wire.TYPE_CONFIG).put("managed", JSONObject().put("flake", "/etc/nixos")))
            c.send(JSONObject().put("type", Wire.TYPE_UPDATES).put("state", "idle"))
            while (true) {
                val req = c.readJson() ?: break
                c.send(JSONObject().put("type", Wire.TYPE_ERROR).put("id", req.optInt("id")).put("message", "no room left"))
            }
        }.use { agent ->
            VmRig(files, agent.dialer).use { rig ->
                rig.boot()
                fun shown() = rig.vm.ui.banners.value.singleOrNull { it.id == BANNER_UPDATES }
                rig.await("the VM's config") { rig.vm.control.config.value?.managedFlake != null && rig.vm.control.updates.value != null }
                rig.onMain { rig.vm.tcpExtra("127.0.0.1:${desk.port}") }
                rig.awaitUp()
                assertNull(rig.onMain { shown() })

                rig.onMain { rig.vm.featureOf(GuestRecord.LOCAL_ID, ManagedFeature::class)!!.startUpdate() }
                rig.await("the VM's failure") { shown() != null }
                val banner = rig.onMain { shown()!! }
                assertTrue(banner.text, banner.text.startsWith("Phone VM: ") && "no room left" in banner.text)

                rig.onMain { banner.actions.single().run() }
                rig.await("the VM") { rig.vm.active.guest.value.id == GuestRecord.LOCAL_ID }
                rig.await("its own banner") { shown()?.text?.startsWith("Phone VM") == false }
            }
        }
    }

    @Test
    fun theServicesNoticeHasEveryHostThatIsUp() {
        rig.boot()
        val (deskId, labId) = listOf(desk, lab).map { m -> rig.onMain { rig.vm.active.add(GuestStore.tcpRecord("127.0.0.1", m.port)).id.also(rig.vm::startGuest) } }
        fun hosts() = rig.vm.notice.value.text.lines().map { it.substringBefore(" · ") }
        fun stops() = rig.vm.notice.value.stops.map { it.id }
        rig.await("a line for each") { hosts() == listOf("Phone VM", "127.0.0.1:${desk.port}", "127.0.0.1:${lab.port}") }
        assertEquals("of two machines behind neither", listOf(GuestRecord.LOCAL_ID), rig.onMain { stops() })

        rig.onMain { rig.vm.activate(labId) }
        rig.await("a button for the one in front too") { stops() == listOf(GuestRecord.LOCAL_ID, labId) }

        rig.onMain { rig.vm.stopGuest(labId) }
        rig.await("its line goes, and the button is the other's") { hosts().size == 2 && stops() == listOf(GuestRecord.LOCAL_ID, deskId) }
        assertFalse(rig.onMain { rig.vm.notice.value.off })
    }

    private fun offering(vararg ports: Int) = RigAgent(config = JSONObject().put("forwards", JSONArray(ports.map { JSONObject().put("name", "web$it").put("guestPort", it).put("hostPort", it) })))

    /** The offers are in one notification: a second host adds to it, and takes along only its own. */
    @Test
    fun theHostsShareTheNotificationOfTheirPorts() {
        offering(5173).use { one ->
            offering(5173).use { other ->
                fun offered() = rig.vm.offerNotices.shown.value.map { it.guest.id to it.port }
                val oneId = rig.onMain { rig.vm.active.add(GuestStore.tcpRecord("127.0.0.1", one.port)).id.also(rig.vm::startGuest) }
                rig.await("its offer") { offered() == listOf(oneId to 5173) }
                val otherId = rig.onMain { rig.vm.active.add(GuestStore.tcpRecord("127.0.0.1", other.port)).id.also(rig.vm::startGuest) }
                rig.await("both offers") { offered() == listOf(oneId to 5173, otherId to 5173) }
                rig.onMain { rig.vm.stopGuest(oneId) }
                rig.await("the other's stays") { offered() == listOf(otherId to 5173) }
            }
        }
    }

    /** Its session goes in the same moment, which cuts off what that still has to do. */
    @Test
    fun aMachineRemovedWhileConnectedGivesItsPhonePortsBack() {
        // Below the ports that the system gives out by itself.
        val (allowed, offered) = generateSequence { Random.nextInt(20_000, 30_000) }.distinct().filter { runCatching { ServerSocket(it).close() }.isSuccess }.take(2).toList()
        fun listens() = runCatching { Socket("127.0.0.1", allowed).close() }.isSuccess
        for (immediate in listOf(true, false)) {
            val rig = VmRig(Files.createTempDirectory("machine-removed").toFile(), phone.dialer, immediate = immediate)
            fun offers() = rig.vm.offerNotices.shown.value.map { it.guest.id to it.phonePort }
            fun connect(agent: RigAgent) = rig.onMain { rig.vm.active.add(GuestStore.tcpRecord("127.0.0.1", agent.port)).id.also(rig.vm::startGuest) }
            offering(allowed, offered).use { one ->
                offering(allowed, offered).use { other ->
                    rig.use {
                        val oneId = connect(one)
                        rig.await("its offers") { offers() == listOf(oneId to allowed, oneId to offered) }
                        val forward = rig.vm.featureOf(oneId, ForwardFeature::class)!!
                        rig.onMain { forward.answerOffer(allowed, allow = true) }
                        rig.await("the forward") { listens() }

                        assertTrue(rig.onMain { rig.vm.active.remove(oneId) })
                        rig.await("the offer's end") { offers().isEmpty() }
                        rig.await("the forward's end") { !listens() }
                        val otherId = connect(other)
                        rig.await("the other's offers of the same ports") { offers() == listOf(otherId to allowed, otherId to offered) }
                    }
                }
            }
        }
    }
}
