package dev.nickolaj.pocketnix.managed

import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.Updates
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.BannerTone
import dev.nickolaj.pocketnix.core.EngineCapabilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ManagedUiTest {
    private fun updates(busy: Boolean = false) = Updates(emptyList(), if (busy) "switching" else "idle", 0, "", "", null, null, 0, null, emptyList(), emptyList())

    @Test
    fun aGuestThePhoneIsWorkingOnShowsItsLastLogLine() {
        val b = updatesBanner(managed = true, updates(busy = true).copy(log = listOf("one", "two")), syncError = null)
        assertEquals("Switching… two", b?.text)
        assertEquals(BannerTone.NEUTRAL, b?.tone)
        assertEquals(listOf("Details"), b?.actions?.map { it.label })
    }

    @Test
    fun onlyAGuestOnThePhonesDiskHasASystemToLookAfter() {
        val local = EngineCapabilities.REMOTE.copy(localDisk = true)
        val serving = ControlChannel.Link.Up("1", features = mapOf(Wire.FEATURE_MANAGED to 1))
        assertEquals(true, looksAfterSystem(local, ControlChannel.Link.Down))
        assertEquals(true, looksAfterSystem(local, serving))
        assertEquals(false, looksAfterSystem(local, ControlChannel.Link.Up("1", features = emptyMap())))
        assertEquals("a remote advertises managed, to refuse it", false, looksAfterSystem(EngineCapabilities.REMOTE, serving))
        assertEquals(emptyList<String>(), managedMenuEntries(managed = true, agentUp = true, updateAvailable = true, system = false).map { it.id })
    }

    @Test
    fun aFailedSyncCanBeRetriedOnceTheGuestIsIdle() {
        val idle = updatesBanner(managed = true, updates(), syncError = "no network")
        assertEquals(true, idle?.text?.contains("no network"))
        assertEquals(BannerTone.ERROR, idle?.tone)
        assertEquals(listOf("Retry", "Details"), idle?.actions?.map { it.label })
        assertEquals(listOf("Details"), updatesBanner(managed = true, updates(busy = true), syncError = "no network")?.actions?.map { it.label })
    }

    @Test
    fun nothingShowsForAnIdleGuestOrOneNotManaged() {
        assertNull(updatesBanner(managed = true, updates(), syncError = null))
        assertNull(updatesBanner(managed = false, updates(busy = true), syncError = null))
        assertNull(updatesBanner(managed = true, u = null, syncError = "no network"))
    }
}
