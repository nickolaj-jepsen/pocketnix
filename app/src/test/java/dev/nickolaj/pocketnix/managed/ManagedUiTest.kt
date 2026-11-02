package dev.nickolaj.pocketnix.managed

import dev.nickolaj.pocketnix.agent.Updates
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ManagedUiTest {
    private fun updates(busy: Boolean = false) = Updates(emptyList(), if (busy) "switching" else "idle", 0, "", "", null, null, 0, null, emptyList(), emptyList())

    @Test
    fun aGuestThePhoneIsWorkingOnShowsItsLastLogLine() {
        val b = updatesBanner(managed = true, updates(busy = true).copy(log = listOf("one", "two")), syncError = null)
        assertEquals("Switching… two", b?.text)
        assertEquals(listOf("Details"), b?.actions?.map { it.label })
    }

    @Test
    fun aFailedSyncCanBeRetriedOnceTheGuestIsIdle() {
        val idle = updatesBanner(managed = true, updates(), syncError = "no network")
        assertEquals(true, idle?.text?.contains("no network"))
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
