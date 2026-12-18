package dev.nickolaj.pocketnix

import android.content.Context
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.Knob
import dev.nickolaj.pocketnix.files.ClipboardFeature
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The clipboard's consent in the app: where a grant is kept, and which records it's held against. */
class ClipboardGrantTest {
    private val files = Files.createTempDirectory("clipboard-grant").toFile()
    private val phone = RigAgent()
    private val machine = RigAgent()
    private val rig = VmRig(files, phone.dialer)
    private val active get() = rig.vm.active
    private val lab = GuestRecord.Remote("lab", "Lab", GuestRecord.Transport.TCP, "127.0.0.1", machine.port, "", "", null)
    private val stored = rig.context.getSharedPreferences("settings-lab", Context.MODE_PRIVATE)

    @Suppress("UNCHECKED_CAST") // a BOOL knob, by KnobTableTest
    private val optIn = rig.vm.knobs.single { it.id == "clipboard.sync" } as Knob<Boolean>

    @After
    fun tearDown() {
        rig.close()
        phone.close()
        machine.close()
        files.deleteRecursively()
    }

    private fun readsOnFocus(): Boolean {
        var read = false
        rig.vm.features.feature(ClipboardFeature::class)!!.focused {
            read = true
            null
        }
        return read
    }

    @Test
    fun aGrantIsInTheMachinesPreferencesAndEndsWithAnEditOrASwitch() {
        assertTrue("the phone's own", rig.onMain { readsOnFocus() })
        rig.onMain {
            active.add(lab)
            active.activate(lab.id)
        }
        rig.awaitUp()
        rig.onMain {
            assertFalse(readsOnFocus())
            rig.vm.settings[optIn] = true
            assertTrue(readsOnFocus())
            assertEquals(setOf("clipboard.sync"), stored.all.filterValues { it is String }.keys)

            // Saved at once, while the app still talks to the machine granted.
            active.edit(lab.copy(host = "other.lan"))
            assertFalse(readsOnFocus())
            assertFalse(rig.vm.settings[optIn])
            active.edit(lab.copy(name = "Laboratory"))
            assertTrue("back, and renamed", readsOnFocus())

            active.edit(lab.copy(host = "other.lan"))
            rig.vm.settings[optIn] = true
            assertFalse("granted to the new machine, and still connected to the old one", readsOnFocus())
            active.edit(lab)

            rig.vm.settings[optIn] = false
            assertFalse(readsOnFocus())
            assertFalse(stored.contains("clipboard.sync"))
            active.activate(GuestRecord.LOCAL_ID)
            assertTrue(readsOnFocus())
        }
    }
}
