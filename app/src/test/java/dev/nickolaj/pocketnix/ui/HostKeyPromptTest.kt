package dev.nickolaj.pocketnix.ui

import dev.nickolaj.pocketnix.GuestRig
import dev.nickolaj.pocketnix.SshFixture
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

    private val firstUse = HostKeyRefusal("desk", null, "SHA256:new")
    private val changed = HostKeyRefusal("desk", "SHA256:old", "SHA256:new")

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun aFirstUseIsAskedAboutAndAYesPinsWhatWasShown() {
        assertNull("nothing to ask", prompt.asking.value)
        refused.value = firstUse
        assertEquals(firstUse, prompt.asking.value)
        assertEquals("a question pins nothing", emptyList<HostKeyRefusal>(), pinned)
        prompt.confirm()
        assertEquals(listOf(firstUse), pinned)
    }

    @Test
    fun aChangedKeyAsksWithBothFingerprints() {
        refused.value = changed
        assertEquals("SHA256:old", prompt.asking.value?.pinned)
        assertEquals("SHA256:new", prompt.asking.value?.offered)
        prompt.confirm()
        assertEquals(listOf(changed), pinned)
    }

    @Test
    fun aNoLeavesItRefusedUntilReviewed() {
        refused.value = changed
        prompt.decline()
        assertNull("no question", prompt.asking.value)
        assertEquals("still said to be waiting", changed, prompt.pending.value)
        assertEquals(emptyList<HostKeyRefusal>(), pinned)
        prompt.review()
        assertEquals(changed, prompt.asking.value)
    }

    @Test
    fun theNextConnectionsRefusalAsksAgainThoughItsKeyIsTheSame() {
        refused.value = firstUse
        prompt.decline()
        refused.value = null
        refused.value = firstUse.copy()
        assertEquals(firstUse, prompt.asking.value)
    }

    @Test
    fun aYesToAKeyThatCantBePinnedAnyMoreClosesTheQuestion() {
        pinWorks = false
        refused.value = changed
        prompt.confirm()
        assertNull(prompt.asking.value)
        assertEquals(emptyList<HostKeyRefusal>(), pinned)
    }

    @Test
    fun confirmWithNothingRefusedPinsNothing() {
        prompt.confirm()
        assertEquals(emptyList<HostKeyRefusal>(), pinned)
    }

    /** First use over a real sshd, and a machine edited to another address, whose pin survives the edit: re-pinning is the prompt's. */
    @Test
    fun aMachineIsTrustedAndAnEditToAnotherIsAskedAboutAgain() = SshFixture().use { fixture ->
        GuestRig(Files.createTempDirectory("host-key-prompt").toFile(), { error("no local VM") }, sshKeys = fixture.keys).use { rig ->
            val realPrompt = HostKeyPrompt(scope, rig.active.refusedHostKey, rig.active::pinHostKey)
            val record = fixture.record.copy(hostKey = null)
            rig.store.put(record)
            fun pin() = (rig.store.find(record.id) as GuestRecord.Remote).hostKey

            rig.onHost { rig.active.activate(record.id) }
            rig.await("the first use's question") { realPrompt.asking.value != null }
            assertEquals(HostKeyRefusal(record.id, null, fixture.sshd.fingerprint()), realPrompt.asking.value)
            assertNull("nothing pinned without a yes", pin())

            rig.onHost { realPrompt.confirm() }
            rig.await("the link up") { rig.control.link.value is ControlChannel.Link.Up }
            assertEquals(fixture.sshd.fingerprint(), pin())
            assertNull(realPrompt.asking.value)

            TestSshd().use { other ->
                other.authorize(fixture.identity.publicLine)
                other.start()
                rig.onHost {
                    rig.active.edit((rig.store.find(record.id) as GuestRecord.Remote).copy(port = other.port))
                    rig.active.stop()
                }
                rig.await("the disconnect") { rig.active.engine.value.state.value == VmState.Stopped }
                assertEquals("the edit kept the pin", fixture.sshd.fingerprint(), pin())

                rig.onHost { rig.active.start() }
                rig.await("the changed key's question") { realPrompt.asking.value != null }
                assertEquals(HostKeyRefusal(record.id, fixture.sshd.fingerprint(), other.fingerprint()), realPrompt.asking.value)
                assertTrue("it refused", rig.active.engine.value.state.value is VmState.Failed)

                rig.onHost { realPrompt.confirm() }
                rig.await("the new machine's link") { rig.control.link.value is ControlChannel.Link.Up }
                assertEquals(other.fingerprint(), pin())
                rig.onHost { rig.active.stop() }
                rig.await("the second disconnect") { rig.active.engine.value.state.value == VmState.Stopped }
            }
        }
    }
}
