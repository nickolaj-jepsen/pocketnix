package dev.nickolaj.pocketnix

import android.content.Context
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.Knob
import dev.nickolaj.pocketnix.files.ClipboardFeature
import dev.nickolaj.pocketnix.ui.KnobForm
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

    /** As the settings and `pocketnix control knob` find it for the guest in front. */
    @Suppress("UNCHECKED_CAST") // a BOOL knob, by KnobTableTest
    private val optIn get() = rig.vm.knobs.single { it.id == "clipboard.sync" } as Knob<Boolean>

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

    /** Each session has a consent of its own, and writing it has only that session forget what it kept of the clipboard. */
    @Test
    fun theSettingsHoldTheConsentOfTheMachineInFront() {
        rig.onMain {
            active.add(lab)
            active.activate(lab.id)
        }
        val own = rig.vm.features.feature(ClipboardFeature::class)!!.optIn
        assertEquals("`pocketnix control knob`", own, optIn)
        assertEquals("the row", own, rig.vm.settingsRows().single { it.knob.id == "clipboard.sync" }.knob)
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
            assertTrue("the settings show it, to be taken back", rig.vm.settings[optIn])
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

    /** It would hold again from the next connect, to the address it was given for. */
    @Test
    fun theSettingsTakeAGrantBackThatReadsAsNoneBeforeTheNextConnect() {
        rig.onMain {
            active.add(lab)
            active.activate(lab.id)
        }
        rig.awaitUp()
        rig.onMain {
            active.edit(lab.copy(host = "other.lan"))
            val row = rig.vm.settingsRows().single { it.knob.id == "clipboard.sync" }
            val form = KnobForm(rig.vm.settings)
            form.edit(row, true)
            form.save(listOf(row))
            assertTrue(stored.contains("clipboard.sync"))
            form.edit(row, false)
            form.save(listOf(row))
            assertFalse(stored.contains("clipboard.sync"))
        }
    }
}
