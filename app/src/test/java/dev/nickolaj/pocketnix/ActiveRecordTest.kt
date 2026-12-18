package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.core.EngineCapabilities
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.HostKeyRefusal
import dev.nickolaj.pocketnix.core.Knob
import dev.nickolaj.pocketnix.core.KnobScope
import dev.nickolaj.pocketnix.core.KnobStorage
import dev.nickolaj.pocketnix.core.KnobType
import dev.nickolaj.pocketnix.core.Visibility
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Whatever changes the active record, the settings read the new one next and what's connected goes with it, with no moment between. */
class ActiveRecordTest {
    private val files = Files.createTempDirectory("active-record").toFile()
    private val phone = RigAgent()
    private val rig = VmRig(files, phone.dialer)
    private val active get() = rig.vm.active
    private val settings get() = rig.vm.settings

    // Nothing listens there, so it's never up for long.
    private val desk = GuestRecord.Remote("desk", "Desk", GuestRecord.Transport.SSH, "127.0.0.1", 1, "me", "", null)

    /** Reads back the record the settings go by. */
    private val record = Knob(
        "test.record",
        KnobType.STRING,
        "",
        Visibility.Always,
        KnobScope.LIVE,
        perGuest = true,
        storage = object : KnobStorage<String> {
            override fun read(guest: GuestRecord) = guest.toString()

            override fun write(guest: GuestRecord, value: String) {}
        }
    )

    @After
    fun tearDown() {
        rig.close()
        phone.close()
        files.deleteRecursively()
    }

    /** Runs [change], then, before anything else can run, has the settings checked against the active record it left. */
    private fun changing(change: () -> Unit): GuestRecord = rig.onMain {
        val flow = settings.flow(record)
        val before = active.guest.value
        change()
        val now = active.guest.value
        assertTrue("the record changed", now != before)
        assertEquals(now.toString(), settings[record])
        assertEquals("and so does a flow from before", now.toString(), flow.value)
        now
    }

    @Test
    fun aSwitchAnEditAPinAndARemoveAreWhatTheSettingsReadNext() {
        rig.onMain { active.add(desk) }
        assertEquals(desk, changing { active.activate(desk.id) })
        rig.await("the connection refused") { !active.engine.value.state.value.up() }
        assertEquals("other.lan", (changing { active.edit(desk.copy(host = "other.lan")) } as GuestRecord.Remote).host)
        assertEquals("SHA256:x", (changing { active.pinHostKey(HostKeyRefusal(desk.id, "other.lan", 1, null, "SHA256:x")) } as GuestRecord.Remote).hostKey)
        assertEquals(GuestRecord.LOCAL_ID, changing { active.remove(desk.id) }.id)
    }

    @Test
    fun theEngineAndWhatItCanDoChangeWithTheRecord() {
        rig.onMain {
            active.add(desk)
            active.activate(desk.id)
            assertEquals(desk, active.connection.value.record)
            assertSame(active.connection.value.engine, active.engine.value)
            assertEquals(EngineCapabilities.REMOTE, active.capabilities.value)

            active.activate(GuestRecord.LOCAL_ID)
            assertEquals(rig.local, active.engine.value)
            assertEquals(rig.local.capabilities, active.capabilities.value)
        }
    }

    /** Its question stays asked: a new engine would forget the refusal it waits on. */
    @Test
    fun aPinThatsRefusedChangesNothing() {
        rig.onMain {
            active.add(desk)
            active.activate(desk.id)
        }
        rig.await("the connection refused") { !active.engine.value.state.value.up() }
        val before = active.connection.value
        assertFalse(rig.onMain { active.pinHostKey(HostKeyRefusal(desk.id, "before-an-edit.lan", 1, null, "SHA256:x")) })
        assertSame(before, active.connection.value)
    }

    /** What a consent has to go by: the machine the app talks to is the one before the edit until it connects again. */
    @Test
    fun anEditOfAGuestThatsUpLeavesTheConnectionsRecord() {
        val agent = RigAgent()
        try {
            val lab = GuestRecord.Remote("lab", "Lab", GuestRecord.Transport.TCP, "127.0.0.1", agent.port, "", "", null)
            rig.onMain {
                active.add(lab)
                active.activate(lab.id)
            }
            rig.awaitUp()
            val engine = active.engine.value
            val edited = lab.copy(host = "other.lan")
            assertEquals(edited, changing { active.edit(edited) })
            assertEquals(lab, active.connection.value.record)
            assertSame(engine, active.engine.value)

            rig.onMain { active.stop() }
            rig.await("the disconnect") { !active.engine.value.state.value.up() && !active.stopping.value }
            rig.onMain { active.start() }
            assertEquals(edited, active.connection.value.record)
            assertNotSame(engine, active.engine.value)
        } finally {
            agent.close()
        }
    }
}
