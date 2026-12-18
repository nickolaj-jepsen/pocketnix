package dev.nickolaj.pocketnix.ui

import dev.nickolaj.pocketnix.SshFixture
import dev.nickolaj.pocketnix.VmRig
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.TestSshd
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.HostKeyRefusal
import dev.nickolaj.pocketnix.core.VmState
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The question about a refused host key: when it's asked, and that only a yes pins, and only what was shown. */
class HostKeyPromptTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val refused = MutableStateFlow<HostKeyRefusal?>(null)
    private val pinned = mutableListOf<HostKeyRefusal>()
    private var pinWorks = true
    private val prompt = HostKeyPrompt(scope, refused) { r -> pinWorks.also { if (it) pinned += r } }

    private val firstUse = HostKeyRefusal("desk", "desk.lan", 22, null, "SHA256:new")
    private val changed = HostKeyRefusal("desk", "desk.lan", 22, "SHA256:old", "SHA256:new")

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun aFirstUseIsAskedAboutAndAYesPinsWhatWasShown() {
        assertNull("nothing to ask", prompt.asking.value)
        refused.value = firstUse
        assertEquals(firstUse, prompt.asking.value)
        assertEquals("a question pins nothing", emptyList<HostKeyRefusal>(), pinned)
        prompt.confirm(firstUse)
        assertEquals(listOf(firstUse), pinned)
    }

    @Test
    fun aChangedKeyAsksWithBothFingerprints() {
        refused.value = changed
        assertEquals("SHA256:old", prompt.asking.value?.pinned)
        assertEquals("SHA256:new", prompt.asking.value?.offered)
        prompt.confirm(changed)
        assertEquals(listOf(changed), pinned)
    }

    @Test
    fun aNoLeavesItRefusedUntilReviewed() {
        refused.value = changed
        prompt.decline(changed)
        assertNull("no question", prompt.asking.value)
        assertEquals("still said to be waiting", changed, prompt.pending.value)
        assertEquals(emptyList<HostKeyRefusal>(), pinned)
        prompt.review()
        assertEquals(changed, prompt.asking.value)
    }

    @Test
    fun theNextConnectionsRefusalAsksAgainThoughItsKeyIsTheSame() {
        refused.value = firstUse
        prompt.decline(firstUse)
        refused.value = null
        refused.value = firstUse.copy()
        assertEquals(firstUse, prompt.asking.value)
    }

    @Test
    fun aYesToAKeyThatCantBePinnedAnyMoreClosesTheQuestion() {
        pinWorks = false
        refused.value = changed
        prompt.confirm(changed)
        assertNull(prompt.asking.value)
        assertEquals(emptyList<HostKeyRefusal>(), pinned)
    }

    @Test
    fun confirmWithNothingRefusedPinsNothing() {
        prompt.confirm(firstUse)
        assertEquals(emptyList<HostKeyRefusal>(), pinned)
    }

    /** A new refusal can land before the screen shows it: a yes is for the fingerprint on screen. */
    @Test
    fun aYesToWhatIsNoLongerRefusedPinsNeitherKey() {
        refused.value = firstUse
        val onScreen = prompt.asking.value!!
        refused.value = firstUse.copy(offered = "SHA256:attacker")
        prompt.confirm(onScreen)
        assertEquals(emptyList<HostKeyRefusal>(), pinned)
        assertEquals("and the new one is asked about", "SHA256:attacker", prompt.asking.value?.offered)
    }

    @Test
    fun aNoIsForTheRefusalOnScreen() {
        refused.value = firstUse
        val onScreen = prompt.asking.value!!
        refused.value = changed
        prompt.decline(onScreen)
        assertEquals(changed, prompt.asking.value)
    }

    @Test
    fun theAddressAskedAboutIsTheRefusalsNotTheRecords() {
        val record = GuestRecord.Remote("desk", "Desk", GuestRecord.Transport.SSH, "new.lan", 2222, "me", "", null)
        assertEquals("me@desk.lan:22", hostKeyAddress(record, firstUse))
    }

    /** An edit under way when a refusal arrives: its key isn't the new address's to pin. */
    @Test
    fun aRefusalFromBeforeAnEditPinsNothing() = SshFixture().use { fixture ->
        VmRig(Files.createTempDirectory("host-key-edit").toFile(), { error("no local VM") }, sshKeys = fixture.keys).use { rig ->
            val record = fixture.record.copy(hostKey = null)
            rig.onMain { rig.vm.active.add(record) }
            rig.onMain { rig.vm.active.activate(record.id) }
            rig.await("the refusal") { rig.vm.active.refusedHostKey.value != null }
            val refusal = rig.vm.active.refusedHostKey.value!!
            rig.onMain { rig.vm.active.edit(record.copy(host = "localhost")) }
            assertFalse(rig.onMain { rig.vm.active.pinHostKey(refusal) })
            assertNull((rig.vm.guests.value.single { it.id == record.id } as GuestRecord.Remote).hostKey)
        }
    }

    /** First use over a real sshd, and a machine edited to another address, whose pin survives the edit: re-pinning is the prompt's. */
    @Test
    fun aMachineIsTrustedAndAnEditToAnotherIsAskedAboutAgain() = SshFixture().use { fixture ->
        VmRig(Files.createTempDirectory("host-key-prompt").toFile(), { error("no local VM") }, sshKeys = fixture.keys).use { rig ->
            val realPrompt = HostKeyPrompt(scope, rig.vm.active.refusedHostKey, rig.vm.active::pinHostKey)
            val record = fixture.record.copy(hostKey = null)
            rig.onMain { rig.vm.active.add(record) }
            fun pin() = (rig.vm.guests.value.single { it.id == record.id } as GuestRecord.Remote).hostKey

            rig.onMain { rig.vm.active.activate(record.id) }
            rig.await("the first use's question") { realPrompt.asking.value != null }
            assertEquals(HostKeyRefusal(record.id, record.host, record.port, null, fixture.sshd.fingerprint()), realPrompt.asking.value)
            assertNull("nothing pinned without a yes", pin())

            rig.onMain { realPrompt.confirm(realPrompt.asking.value!!) }
            rig.await("the link up") { rig.vm.control.link.value is ControlChannel.Link.Up }
            assertEquals(fixture.sshd.fingerprint(), pin())
            assertNull(realPrompt.asking.value)

            TestSshd().use { other ->
                other.authorize(fixture.identity.publicLine)
                other.start()
                rig.onMain {
                    rig.vm.active.edit((rig.vm.guests.value.single { it.id == record.id } as GuestRecord.Remote).copy(port = other.port))
                    rig.vm.active.stop()
                }
                rig.await("the disconnect") { rig.vm.active.engine.value.state.value == VmState.Stopped }
                assertEquals("the edit kept the pin", fixture.sshd.fingerprint(), pin())

                rig.onMain { rig.vm.active.start() }
                rig.await("the changed key's question") { realPrompt.asking.value != null }
                assertEquals(HostKeyRefusal(record.id, record.host, other.port, fixture.sshd.fingerprint(), other.fingerprint()), realPrompt.asking.value)
                assertTrue("it refused", rig.vm.active.engine.value.state.value is VmState.Failed)

                rig.onMain { realPrompt.confirm(realPrompt.asking.value!!) }
                rig.await("the new machine's link") { rig.vm.control.link.value is ControlChannel.Link.Up }
                assertEquals(other.fingerprint(), pin())
                rig.onMain { rig.vm.active.stop() }
                rig.await("the second disconnect") { rig.vm.active.engine.value.state.value == VmState.Stopped }
            }
        }
    }
}
