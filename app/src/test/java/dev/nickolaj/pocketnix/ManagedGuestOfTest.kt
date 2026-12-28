package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.core.AppInfo
import dev.nickolaj.pocketnix.core.FeatureHarness
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.Knob
import dev.nickolaj.pocketnix.core.KnobScope
import dev.nickolaj.pocketnix.core.KnobType
import dev.nickolaj.pocketnix.core.Visibility
import dev.nickolaj.pocketnix.gui.DesktopApps
import dev.nickolaj.pocketnix.gui.GuestPackage
import dev.nickolaj.pocketnix.managed.ManagedFeature
import dev.nickolaj.pocketnix.managed.ManagedPhone
import dev.nickolaj.pocketnix.managed.ManagedStore
import dev.nickolaj.pocketnix.managed.Selections
import java.io.File
import java.nio.file.Files
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The launcher sees a managed guest's selections and package list through [ManagedGuestOf]. */
class ManagedGuestOfTest {
    private val dir = Files.createTempDirectory("managed-guest").toFile()

    private class Store(
        override var selections: Selections? = null,
        override var rebuildPending: Boolean = false,
        override var packages: Set<String> = emptySet()
    ) : ManagedStore {
        override fun restore(o: JSONObject) = error("nothing to restore here")
    }

    private inner class Phone : ManagedPhone {
        override val disk = File(dir, "disk.img")
        override val packageDir = dir
        override fun grow(part: File) = error("no setup here")
        override fun putInPlace(part: File, check: () -> Unit) = error("no setup here")
        override fun keepAlive() {}
        override fun diskAllocated() = 0L
        override fun freeGb() = 0
    }

    private val harness = FeatureHarness()
    private val store = Store()
    private val feature = ManagedFeature(
        Phone(),
        store,
        AppInfo("0.4.0", debug = false),
        FeatureHarness.DefaultKnobs,
        Knob("releaseUrl", KnobType.STRING, "", Visibility.Always, KnobScope.LIVE, perGuest = false),
        harness.scope
    )
    private val guest = ManagedGuestOf(feature)

    @After
    fun tearDown() {
        harness.close()
        dir.deleteRecursively()
    }

    /** What [guest] says of desktop apps once the feature knows [services], or no choices at all, and the [rebuildPending]. */
    private fun desktopApps(services: Set<String>?, rebuildPending: Boolean = false): DesktopApps? {
        store.selections = services?.let { Selections("alice", it) }
        store.rebuildPending = rebuildPending
        feature.guestChanged(GuestRecord.Local("phone", "avf"))
        return runBlocking { guest.desktopApps.first() }
    }

    @Test
    fun theSwitchSaysWhetherDesktopAppsAreOnOrStillToCome() {
        assertNull(desktopApps(null))
        assertEquals(DesktopApps.OFF, desktopApps(setOf("ssh")))
        assertEquals(DesktopApps.OFF, desktopApps(emptySet(), rebuildPending = true))
        assertEquals(DesktopApps.COMING, desktopApps(setOf("gui"), rebuildPending = true))
        assertEquals(DesktopApps.ON, desktopApps(setOf("gui")))
    }

    /** The search stays open under the sheet that removes one. */
    @Test
    fun aRemovedPackageIsNoLongerKept() = runBlocking {
        fun keep(packages: Set<String>) {
            store.packages = packages
            feature.guestChanged(GuestRecord.Local("phone", "avf"))
        }
        keep(setOf("hello", "firefox"))
        val kept = guest.kept.stateIn(harness.scope)
        assertEquals(setOf("hello", "firefox"), kept.value)
        keep(setOf("firefox"))
        harness.awaitTrue("the removal") { kept.value == setOf("firefox") }
    }

    @Test
    fun theSearchFindsTheReleasesPackages() = runBlocking {
        GZIPOutputStream(File(dir, feature.release.packageIndex()).outputStream()).bufferedWriter().use {
            it.write("hello\t2.12\tSays hello\nfirefox\t140\tA browser\n")
        }
        val search = guest.packages()
        assertEquals(listOf(GuestPackage("firefox", "140", "A browser")), search.search("browser", 20))
    }
}
