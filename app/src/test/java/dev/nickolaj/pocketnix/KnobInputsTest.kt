package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.Knob
import dev.nickolaj.pocketnix.core.KnobScope
import dev.nickolaj.pocketnix.core.KnobType
import dev.nickolaj.pocketnix.core.Visibility
import dev.nickolaj.pocketnix.core.VisibilityContext
import java.io.Closeable
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A [Visibility.When] knob on the real [Vm]: what its predicate sees, and its flow following that. */
class KnobInputsTest {
    private val root = Files.createTempDirectory("knob-inputs").toFile()
    private val phone = RigAgent(mapOf("gui" to 2))
    private val closing = mutableListOf<Closeable>(phone)

    private fun rig(engines: Set<String> = setOf("avf")) = VmRig(File(root, "files${closing.size}").apply { mkdirs() }, phone.dialer, engines).also { closing += it }

    @After
    fun tearDown() {
        closing.asReversed().forEach { it.close() }
        root.deleteRecursively()
    }

    private fun knob(id: String = "test.knob", shown: (VisibilityContext) -> Boolean) = Knob(id, KnobType.STRING, "default", Visibility.When(shown), KnobScope.BEFORE_BOOT, perGuest = true)

    private val needsGui = knob { it.features?.containsKey("gui") == true }

    @Test
    fun aWhenKnobSeesTheEnginesAndTheBuild() {
        val both = knob { "avf" in it.engines && "qemu" in it.engines && it.app.debug }
        assertTrue(rig(setOf("avf", "qemu")).vm.settings.visible(both))
        assertFalse(rig(setOf("avf")).vm.settings.visible(both))
    }

    @Test
    fun aKnobsFlowFollowsTheFeaturesWhenTheLinkComesUp() {
        val rig = rig()
        val s = rig.vm.settings
        s[needsGui] = "stored"
        val flow = s.flow(needsGui)
        assertFalse(s.visible(needsGui))
        assertEquals("default", s[needsGui])
        assertEquals("default", flow.value)

        rig.boot()

        rig.await("the flow") { flow.value == "stored" }
        assertTrue(s.visible(needsGui))
    }

    @Test
    fun theFeaturesLastSeenOutliveTheLink() {
        val rig = rig()
        rig.boot()
        rig.await("the features") { rig.vm.settings.visible(needsGui) }
        rig.onMain { rig.local.forceStop() }
        rig.awaitDown()

        assertTrue(rig.vm.settings.visible(needsGui))
        assertEquals("set", setKnob(rig.vm.settings, rig.vm.knobs + needsGui, needsGui.id, "set"))
    }

    /** What `bench --knob` does on a stopped VM, for a knob that doesn't hide without features. */
    @Test
    fun aPredicateDecidesWhatNoFeaturesMean() {
        val rig = rig()
        val unlessToldOtherwise = knob { it.features == null || "video" in it.features!! }
        val s = rig.vm.settings
        val flow = s.flow(unlessToldOtherwise)

        assertEquals("set", setKnob(s, rig.vm.knobs + unlessToldOtherwise, unlessToldOtherwise.id, "set"))
        assertEquals("set", flow.value)

        rig.boot()
        rig.await("the flow") { flow.value == "default" }
        assertFalse(s.visible(unlessToldOtherwise))
    }

    @Test
    fun eachGuestHasItsOwnFeatures() {
        val desk = RigAgent(mapOf("terminal" to 1)).also { closing += it }
        val rig = rig()
        val s = rig.vm.settings
        val flow = s.flow(needsGui)
        s[needsGui] = "the phone's"
        rig.boot()
        rig.await("the local guest's features") { s.visible(needsGui) }

        rig.onMain { rig.vm.tcpExtra("127.0.0.1:${desk.port}") }

        rig.await("the switch") { rig.vm.active.guest.value is GuestRecord.Remote && rig.vm.control.link.value is ControlChannel.Link.Up }
        rig.await("the remote's features") { !s.visible(needsGui) }
        assertEquals("default", flow.value)
        assertTrue("the local guest keeps what it had", rig.vm.active.forLocal.visible(needsGui))
    }

    @Test
    fun aRemovedGuestsFeaturesGoWithIt() {
        val desk = RigAgent(mapOf("gui" to 1)).also { closing += it }
        val rig = rig()
        val s = rig.vm.settings
        rig.onMain { rig.vm.tcpExtra("127.0.0.1:${desk.port}") }
        rig.await("the remote's features") { rig.vm.active.guest.value is GuestRecord.Remote && s.visible(needsGui) }
        val record = rig.vm.active.guest.value as GuestRecord.Remote

        assertTrue(rig.onMain { rig.vm.active.remove(record.id) })

        rig.await("the switch") { rig.vm.active.guest.value is GuestRecord.Local }
        assertFalse("a new record under its id starts with none", s.of(record).visible(needsGui))
    }
}
