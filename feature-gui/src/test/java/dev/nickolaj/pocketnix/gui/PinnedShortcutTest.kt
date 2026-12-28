package dev.nickolaj.pocketnix.gui

import dev.nickolaj.pocketnix.core.GuestRecord
import org.junit.Assert.assertEquals
import org.junit.Test

/** A pin holds the intent it was made with, for good: those from before guest records name no guest. */
class PinnedShortcutTest {
    private val local = GuestRecord.Local("This phone", "avf")
    private val desk = GuestRecord.Remote("desk", "Desk", GuestRecord.Transport.SSH, "desk.lan", 22, "me", "", null)
    private val guests = listOf(local, desk)

    private fun target(app: String, query: Map<String, String> = emptyMap()) = GuiWindowActivity.appTarget("pocketnix-gui", "app", listOf(app), query::get)

    @Test
    fun aPinFromBeforeGuestRecordsIsTheLocalGuests() {
        assertEquals(GuestRecord.LOCAL_ID, target("firefox")?.guest)
        assertEquals("firefox", target("firefox")?.app)
    }

    @Test
    fun itResolvesToTheLocalGuestWhicheverIsActive() {
        val wanted = target("firefox")!!.guest
        assertEquals(LaunchGuest.Active, GuiWindowActivity.launchGuest(wanted, local, guests))
        assertEquals("on a remote, it asks to switch to the local guest", LaunchGuest.Other(local), GuiWindowActivity.launchGuest(wanted, desk, guests))
    }

    @Test
    fun aRemotesPinNamesItsGuest() {
        val wanted = target("firefox", mapOf("guest" to "desk"))!!.guest
        assertEquals("desk", wanted)
        assertEquals(LaunchGuest.Other(desk), GuiWindowActivity.launchGuest(wanted, local, guests))
        assertEquals(LaunchGuest.Active, GuiWindowActivity.launchGuest(wanted, desk, guests))
        assertEquals("the guest was removed", LaunchGuest.Gone, GuiWindowActivity.launchGuest(wanted, local, listOf(local)))
    }

    @Test
    fun onlyALaunchForANewWindowSaysSo() {
        assertEquals(true, target("firefox", mapOf("new" to "7f1c"))?.newWindow)
        assertEquals("a pin", false, target("firefox")?.newWindow)
    }

    /** The ids Android holds existing pins under. */
    @Test
    fun theLocalGuestsShortcutIdsAreAsTheyWere() {
        assertEquals("app:firefox", AppShortcuts.shortcutId(GuestRecord.LOCAL_ID, "app:", "firefox"))
        assertEquals("recent-main:firefox", AppShortcuts.shortcutId(GuestRecord.LOCAL_ID, "recent-main:", "firefox"))
        assertEquals(GuestRecord.LOCAL_ID, AppShortcuts.guestOf("app:firefox"))
        assertEquals("firefox", AppShortcuts.appOf("app:firefox"))
    }

    @Test
    fun aRemotesShortcutIdsAreItsOwn() {
        val id = AppShortcuts.shortcutId("desk", "app:", "org.gnome.Calculator:x")
        assertEquals("desk", AppShortcuts.guestOf(id))
        assertEquals("org.gnome.Calculator:x", AppShortcuts.appOf(id))
        assertEquals("a local app of the same name is another pin", false, id == AppShortcuts.shortcutId(GuestRecord.LOCAL_ID, "app:", "org.gnome.Calculator:x"))
    }

    @Test
    fun aPinSaysWhichHostItsAppIsOnWhereThatNeedsTelling() {
        assertEquals("Calculator on Desk", AppShortcuts.longLabel("Calculator", "Desk"))
        assertEquals("Calculator", AppShortcuts.longLabel("Calculator", null))
    }

    /** Whichever host is in front: the others' apps don't change meanwhile, but their names do. */
    @Test
    fun pinsFollowAHostThatIsAddedRenamedOrRemoved() {
        val alone = mapOf("app:foot" to ("Foot" to "Foot"))
        assertEquals("a second host", mapOf("app:foot" to "Foot on This phone"), AppShortcuts.renamed(alone, mapOf(GuestRecord.LOCAL_ID to "This phone", "desk" to "Desk")))

        val two = mapOf("app:foot" to ("Foot" to "Foot on This phone"), "@desk/app:foot" to ("Foot" to "Foot on Desk"))
        assertEquals("a rename", mapOf("@desk/app:foot" to "Foot on Work"), AppShortcuts.renamed(two, mapOf(GuestRecord.LOCAL_ID to "This phone", "desk" to "Work")))
        assertEquals("one alone again", mapOf("app:foot" to "Foot", "@desk/app:foot" to "Foot"), AppShortcuts.renamed(two, emptyMap()))
    }

    @Test
    fun guestRamIsOfferedOnlyToAGuestWhoseEngineHasIt() {
        val avf = dev.nickolaj.pocketnix.core.EngineCapabilities.REMOTE.copy(guestRam = dev.nickolaj.pocketnix.core.GuestRamSpec(0x8000_0000))
        assertEquals(true, guestRamOffered(avf, mapped = true))
        assertEquals("the local VM's RAM, behind a remote", false, guestRamOffered(dev.nickolaj.pocketnix.core.EngineCapabilities.REMOTE, mapped = true))
        assertEquals(false, guestRamOffered(avf, mapped = false))
    }

    @Test
    fun aPoppedOutWindowNamesItsHostWhereThatNeedsTelling() {
        assertEquals("notes.txt · Desk", GuiWindowActivity.windowTitle("notes.txt", "Desk"))
        assertEquals("notes.txt", GuiWindowActivity.windowTitle("notes.txt", null))
    }

    @Test
    fun poppedOutWindowTargetPreservesOwningGuest() {
        val localWindow = GuiWindowActivity.windowTarget("pocketnix-gui", "window", listOf("inst1", "7"), emptyMap<String, String>()::get)
        assertEquals(GuiWindowActivity.WindowTarget("inst1", 7, GuestRecord.LOCAL_ID), localWindow)

        val remoteWindow = GuiWindowActivity.windowTarget("pocketnix-gui", "window", listOf("inst2", "7"), mapOf("guest" to "desk")::get)
        assertEquals(GuiWindowActivity.WindowTarget("inst2", 7, "desk"), remoteWindow)
    }
}
