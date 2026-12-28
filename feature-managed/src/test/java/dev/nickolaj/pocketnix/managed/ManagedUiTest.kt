package dev.nickolaj.pocketnix.managed

import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.Plan
import dev.nickolaj.pocketnix.agent.Updates
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.BannerTone
import dev.nickolaj.pocketnix.core.EngineCapabilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ManagedUiTest {
    private val storePath = "/nix/store/0c0sbn5yk2sj4m8y3nqwd1c8q9dkpzwb-nixos-system-phone-26.05"

    private fun updates(state: String = "idle") = Updates(emptyList(), state, 0, "", "", null, null, 0, null, emptyList(), emptyList())

    private fun labels(u: Updates, failures: Map<Work, Failure>) = updatesBanner(managed = true, u, failures = failures)?.actions?.map { it.label }

    @Test
    fun aGuestThePhoneIsWorkingOnShowsItsLastLogLine() {
        val b = updatesBanner(managed = true, updates("switching").copy(log = listOf("one", "two")))
        assertEquals("Switching… two", b?.text)
        assertEquals(BannerTone.NEUTRAL, b?.tone)
        assertEquals(listOf("Details"), b?.actions?.map { it.label })
    }

    @Test
    fun aStorePathDoesNotPushTheMovingPartOut() {
        val b = updatesBanner(managed = true, updates("fetching").copy(available = storePath, log = listOf("copying path '$storePath' from 'https://cache.nixos.org'")))
        assertEquals("Downloading the update… copying path 'nixos-system-phone-26.05' from 'https://cache.nixos.org'", b?.text)
    }

    @Test
    fun applyingAChoiceIsNotSaidToCheckForAnUpdate() {
        for (state in listOf("checking", "fetching", "switching")) {
            assertTrue(state, updateStatus(updates(state), Work.CHOICES).startsWith("Applying your changes"))
            assertFalse(state, updateStatus(updates(state), Work.UPDATE).startsWith("Applying your changes"))
        }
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
    fun aWaitingUpdateShowsOnTheOneEntryForTheSystem() {
        assertEquals(listOf("System and updates"), managedMenuEntries(managed = false, agentUp = true, updateAvailable = false).map { it.label })
        assertEquals(listOf("System and updates (update ready)"), managedMenuEntries(managed = false, agentUp = true, updateAvailable = true).map { it.label })
    }

    @Test
    fun theEntriesAreGreyWithoutAnAgent() {
        assertEquals(mapOf(MENU_CONFIGURE to false, MENU_UPDATES to false), managedMenuEntries(managed = true, agentUp = false, updateAvailable = false).associate { it.id to it.enabled })
    }

    @Test
    fun choicesThatWontApplyCanBeTriedAgainOnceTheGuestIsIdle() {
        val failures = mapOf(Work.CHOICES to Failure("no network"))
        val idle = updatesBanner(managed = true, updates(), failures = failures)
        assertEquals("Packages and services aren't applied yet: no network", idle?.text)
        assertEquals(BannerTone.ERROR, idle?.tone)
        assertEquals(listOf("Try again", "Open"), labels(updates(), failures))
        assertEquals(listOf("Details"), labels(updates("switching"), failures))
    }

    @Test
    fun choicesThatWouldCompileWaitForAYes() {
        val b = updatesBanner(managed = true, updates(), failures = mapOf(Work.CHOICES to Failure("would build on the phone", Plan(0, listOf("portal-1.0")))))
        assertEquals(BannerTone.ACCENT, b?.tone)
        assertEquals("trying again would stop at the same place", listOf("Open"), b?.actions?.map { it.label })
    }

    /** What a sheet that's closed by then began. */
    @Test
    fun aQuestionLeadsToTheSheetItIsAskedOn() {
        var opened = ""
        fun press(question: Work) {
            updatesBanner(managed = true, updates(), question = question, details = { opened = "system" }, open = { opened = "packages" })!!.actions.single().run()
        }
        press(Work.UPDATE)
        assertEquals("system", opened)
        press(Work.PACKAGES)
        assertEquals("packages", opened)
    }

    @Test
    fun anUpdateThatFailedSaysSoUntilItIsRead() {
        val b = updatesBanner(managed = true, updates(), failures = mapOf(Work.UPDATE to Failure("no network")))
        assertEquals("The update failed: no network", b?.text)
        assertEquals(listOf("Details"), b?.actions?.map { it.label })
    }

    @Test
    fun nothingShowsForAnIdleGuestOrOneNotManaged() {
        assertNull(updatesBanner(managed = true, updates()))
        assertNull(updatesBanner(managed = false, updates("switching")))
        assertNull(updatesBanner(managed = true, u = null, failures = mapOf(Work.CHOICES to Failure("no network"))))
    }

    @Test
    fun theSheetShowsAnErrorOnceAndNoneOfAChangeThatWaitsForAYes() {
        val failed = updates().copy(error = "no network")
        assertEquals("The update failed: no network", systemFailure(null, mapOf(Work.UPDATE to Failure("no network")), failed))
        assertEquals("an error no one here asked for", "Failed: no network", systemFailure(null, emptyMap(), failed))
        assertEquals("a check that failed after them", "Failed: no such flake", systemFailure(null, mapOf(Work.CHOICES to Failure("no network")), updates().copy(error = "no such flake")))
        assertNull("the other sheet's", systemFailure(null, mapOf(Work.PACKAGES to Failure("no network")), failed))
        val plan = Plan(0, listOf("portal-1.0"))
        assertNull(systemFailure(null, mapOf(Work.CHOICES to Failure("would build on the phone", plan)), updates().copy(error = "would build on the phone", blocked = plan)))
    }
}
