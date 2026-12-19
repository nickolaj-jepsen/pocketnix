package dev.nickolaj.pocketnix.managed

import dev.nickolaj.pocketnix.core.FakeContext
import dev.nickolaj.pocketnix.core.GuestRecord
import java.io.File
import java.io.IOException
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** [ManagedPrefs] given back what it was earlier. */
class ManagedPrefsTest {
    private val context = FakeContext(File("/nonexistent"))
    private val prefs = ManagedPrefs(context) { GuestRecord.Local("test", "avf") }

    /** A snapshot as the checkpoint's note keeps it: as text. */
    private fun stored() = JSONObject(prefs.snapshot().toString())

    private fun change() {
        prefs.selections = Selections("bob", setOf("podman"))
        prefs.rebuildPending = false
        prefs.packages = setOf("hello")
    }

    @Test
    fun aSnapshotBringsEveryChoiceBack() {
        prefs.selections = Selections("alice", setOf("ssh", "gui"), keepGenerations = 3)
        prefs.rebuildPending = true
        prefs.packages = setOf("ripgrep", "fd")
        val snapshot = stored()
        change()
        prefs.restore(snapshot)
        assertEquals(Selections("alice", setOf("ssh", "gui"), keepGenerations = 3), prefs.selections)
        assertTrue(prefs.rebuildPending)
        assertEquals(setOf("ripgrep", "fd"), prefs.packages)
    }

    @Test
    fun aGuestThatWasNeverSetUpIsSoAgain() {
        val snapshot = stored()
        change()
        prefs.rebuildPending = true
        prefs.restore(snapshot)
        assertNull(prefs.selections)
        assertFalse(prefs.rebuildPending)
        assertEquals(emptySet<String>(), prefs.packages)
    }

    @Test
    fun aRestoreThatIsntSavedThrows() {
        val snapshot = stored()
        context.commitsFail = true
        assertThrows(IOException::class.java) { prefs.restore(snapshot) }
    }

    @Test
    fun aSnapshotItCantReadChangesNothing() {
        change()
        for (key in listOf("rebuildPending", "packages")) {
            assertThrows(key, JSONException::class.java) { prefs.restore(stored().put("selections", JSONObject.NULL).apply { remove(key) }) }
        }
        assertThrows(JSONException::class.java) { prefs.restore(stored().put("selections", JSONObject())) }
        assertEquals(Selections("bob", setOf("podman")), prefs.selections)
        assertEquals(setOf("hello"), prefs.packages)
    }
}
