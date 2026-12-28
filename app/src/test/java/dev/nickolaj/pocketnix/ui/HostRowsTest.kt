package dev.nickolaj.pocketnix.ui

import dev.nickolaj.pocketnix.Checkpoints
import dev.nickolaj.pocketnix.JobRunner
import dev.nickolaj.pocketnix.KnobRegistry
import dev.nickolaj.pocketnix.KnobRow
import dev.nickolaj.pocketnix.MENU_CHECKPOINT
import dev.nickolaj.pocketnix.RemoteSignals
import dev.nickolaj.pocketnix.SettingsPlace
import dev.nickolaj.pocketnix.SettingsSection
import dev.nickolaj.pocketnix.agent.Updates
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.appBanners
import dev.nickolaj.pocketnix.appMenuEntries
import dev.nickolaj.pocketnix.core.EngineCapabilities
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.HostKeyRefusal
import dev.nickolaj.pocketnix.core.MenuEntry
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.engine.disk.Checkpoint
import dev.nickolaj.pocketnix.gui.guiMenuEntries
import dev.nickolaj.pocketnix.managed.managedMenuEntries
import dev.nickolaj.pocketnix.managed.updateStatus
import dev.nickolaj.pocketnix.shown
import dev.nickolaj.pocketnix.terminal.terminalMenuEntries
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a host's page lists, and what stands under each. */
class HostRowsTest {
    private val phone = GuestRecord.Local("Phone VM", "avf")
    private val desk = GuestRecord.Remote("desk", "workstation", GuestRecord.Transport.SSH, "10.0.0.2", 22, "nick", "", null)

    private val bothDesktops = mapOf(Wire.FEATURE_GUI to 2, Wire.FEATURE_VIDEO to 1)
    private val clipboard = KnobRow(KnobRegistry.keepScreenOn, "Send this phone's clipboard", section = SettingsSection.HOST, remoteOnly = true)

    private fun settings(local: Boolean, features: Map<String, Int>? = null) = (listOf(clipboard) + KnobRegistry.rows).filter { it.section == SettingsSection.HOST }.shown(SettingsPlace(local, features, allCores = true)) { true }

    private fun entries(running: Boolean = true, agentUp: Boolean = true, managed: Boolean = true, desktop: Boolean = false, checkpoint: String? = "Checkpoint (14:02)") = appMenuEntries(agentUp, running, bootMenu = true, canStart = true, checkpoint = checkpoint) + terminalMenuEntries(true, agentUp) + managedMenuEntries(managed, agentUp, updateAvailable = true) + guiMenuEntries(desktop)

    private fun machineEntries(desktop: Boolean = false) = appMenuEntries(agentUp = true, running = true, bootMenu = false, canStart = true, power = false, console = false) + guiMenuEntries(desktop)

    private fun updates(state: String, available: Boolean = false) = Updates(emptyList(), state, 0, "", "", "/nix/store/a-system".takeIf { available }, null, 0, null, emptyList(), emptyList())

    private fun titled(sections: List<HostSection>) = sections.map { s -> s.title to s.rows.map { it.label } }

    private fun List<HostSection>.row(label: String) = flatMap { it.rows }.single { it.label == label }

    private fun List<HostSection>.link(label: String) = row(label) as HostRow.Link

    @Test
    fun aVmsRowsInTheirOrder() {
        val facts = HostFacts(phone, entries(desktop = true), settings(local = true, bothDesktops), jobs = JobRunner.Standing(listOf("backup")), sharesFolders = true)
        assertEquals(
            listOf(
                null to listOf("Console", "Whole desktop", "Details"),
                "System" to listOf("System and updates", "Packages and services", "Checkpoint", "Restart with boot menu…"),
                "This VM" to listOf(
                    "Memory",
                    "Start the VM when the phone boots",
                    "Shared folders",
                    "Let the VM keep the phone awake",
                    "Scheduled jobs",
                    "Show desktop apps as",
                    "Use all of the phone's cores",
                    "Network",
                    "Name"
                )
            ),
            titled(hostSections(facts))
        )
    }

    @Test
    fun aMachinesRowsInTheirOrder() {
        val facts = HostFacts(desk, machineEntries(desktop = true), settings(local = false, bothDesktops), sharesFolders = true)
        assertEquals(
            listOf(
                null to listOf("Whole desktop", "Details"),
                "This machine" to listOf("Name and address", "Send this phone's clipboard", "Notifications while disconnected", "Shared folders", "Show desktop apps as", "Remove…")
            ),
            titled(hostSections(facts))
        )
    }

    @Test
    fun whatAHostHasntGotHasNoRow() {
        val vm = titled(hostSections(HostFacts(phone, entries(managed = false, checkpoint = null), settings(local = true)))).toMap()
        assertEquals(listOf("Console", "Details"), vm[null])
        assertEquals(listOf("System and updates", "Restart with boot menu…"), vm["System"])
        assertFalse("without any", "Scheduled jobs" in vm.getValue("This VM"))
        val machine = titled(hostSections(HostFacts(desk, machineEntries(), settings(local = false)))).toMap()
        assertEquals(listOf("Name and address", "Send this phone's clipboard", "Notifications while disconnected", "Remove…"), machine["This machine"])
    }

    /** The agent carries out what the system's sheets ask; a checkpoint is made of a VM that's off as well. */
    @Test
    fun withTheVmOffTheSystemIsGreyAndTheCheckpointIsnt() {
        val off = hostSections(HostFacts(phone, entries(running = false, agentUp = false)))
        assertFalse(off.link("System and updates").enabled)
        assertFalse(off.link("Packages and services").enabled)
        assertTrue(off.link("Checkpoint").enabled)
        assertTrue(off.link("Start with boot menu").enabled)
    }

    @Test
    fun aRowDoesWhatItsEntryDoes() {
        var ran = 0
        hostSections(HostFacts(phone, listOf(MenuEntry(MENU_CHECKPOINT, "Checkpoint (14:02)") { ran++ }))).link("Checkpoint").run()
        assertEquals(1, ran)
    }

    @Test
    fun aRowThatOnlyAsksOrActsHasNoArrow() {
        val vm = hostSections(HostFacts(phone, entries()))
        assertTrue(vm.link("Console").opens)
        assertFalse(vm.link("Restart with boot menu…").opens)
        val remove = hostSections(HostFacts(desk)).link("Remove…")
        assertFalse(remove.opens)
        assertTrue(remove.destroys)
    }

    @Test
    fun aMachinesAddressStandsUnderItsRow() {
        fun under(connectedBy: GuestRecord.Remote?) = hostSections(HostFacts(desk, connectedBy = connectedBy)).row("Name and address").detail
        assertEquals("nick@10.0.0.2:22", under(null))
        assertEquals("another name is no other address", "nick@10.0.0.2:22", under(desk.copy(name = "desk")))
        assertEquals("nick@10.0.0.2:22, from the next connect", under(desk.copy(host = "10.0.0.1")))
    }

    @Test
    fun theWatchsSwitchSaysWhatItBringsOrWhyNothing() {
        val on = hostSections(HostFacts(desk.copy(watch = true), watch = "2 terminals: a, b")).row("Notifications while disconnected") as HostRow.Switch
        assertTrue(on.on)
        assertEquals("2 terminals: a, b", on.detail)
        assertFalse((hostSections(HostFacts(desk)).row("Notifications while disconnected") as HostRow.Switch).on)
    }

    @Test
    fun anUpdateThatsReadyOrUnderWayStandsUnderTheSystem() {
        fun under(updates: Updates?) = hostSections(HostFacts(phone, entries(), updates = updates)).row("System and updates").detail
        assertNull(under(null))
        assertNull(under(updates("idle")))
        assertEquals("Update ready", under(updates("idle", available = true)))
        val building = updates("building", available = true)
        assertEquals("what the sheet itself says of it", updateStatus(building), under(building))
    }

    @Test
    fun aCheckpointSaysWhenItIsFromAndWhatItTakes() {
        val at: (Long) -> String = { "14:02" }
        assertEquals("A copy of the disk to go back to", checkpointDetail(Checkpoints.State(), at))
        assertEquals("14:02, 900 MiB", checkpointDetail(Checkpoints.State(taken = Checkpoint.Taken(at = 1, allocated = 900L shl 20)), at))
        assertEquals("Making a checkpoint…", checkpointDetail(Checkpoints.State(work = Checkpoints.Work.Copying(34)), at))
    }

    /** The way back from a no to the jobs' question, which is asked but once. */
    @Test
    fun theJobsAreNamedOrSayWhatTheyLack() {
        var asked = 0
        fun row(lacks: JobRunner.Lack?) = hostSections(HostFacts(phone, jobs = JobRunner.Standing(listOf("backup", "sync"), lacks)), HostActions(allowJobs = { asked++ })).row("Scheduled jobs")
        assertEquals("backup, sync", row(null).detail)
        val off = row(JobRunner.Lack.UNRESTRICTED_BATTERY) as HostRow.Link
        assertEquals("Off: needs unrestricted battery use", off.detail)
        off.run()
        assertEquals(1, asked)
        assertTrue("nothing for Android to allow", row(JobRunner.Lack.WAKE_LOCKS) is HostRow.Fact)
    }

    @Test
    fun theStateStandsAloneWithoutWhatIsSaidElsewhere() {
        assertEquals("Running", pageStatus(GuestStatus(VmPhase.Running("nixos"), boots = true)))
        assertEquals("Booting…", pageStatus(GuestStatus(VmPhase.Booting, boots = true)))
        assertEquals("Connected", pageStatus(GuestStatus(VmPhase.Running("nixos"), boots = false)))
        assertFalse("no route" in pageStatus(GuestStatus(VmPhase.Failed("no route"), boots = false)))
        assertTrue("too old" in pageStatus(GuestStatus(VmPhase.Refused("too old"), boots = false)))
    }

    /** A machine's key may be right again, with nobody having looked at the banner about it. */
    @Test
    fun oneThatFailedCanBeConnectedInOnePlace() {
        val failed = GuestStatus(VmPhase.Failed("why"), boots = false)
        fun ways(link: RemoteSignals): List<String> {
            val banners = appBanners("desk", serviceRefused = false, running = false, failed.phase, EngineCapabilities.REMOTE, link, start = {})
            return banners.flatMap { b -> b.actions.map { it.label } } + listOfNotNull(pageStart(failed, up = false, canStart = true, banners))
        }
        assertEquals(listOf("Try again"), ways(RemoteSignals()))
        assertEquals(listOf("Review", "Connect"), ways(RemoteSignals(hostKey = HostKeyRefusal("desk", "h", 22, "SHA256:a", "SHA256:b"))))
    }

    @Test
    fun aMachineSaysForHowLongItIsConnected() {
        val connected = GuestStatus(VmPhase.Running("nixos"), boots = false)
        assertEquals("12 min", connectedFor(connected, 12 * 60_000L + 30_000))
        assertEquals("2 h 5 min", connectedFor(connected, 125 * 60_000L))
        assertNull("at first", connectedFor(connected, 30_000))
        assertNull(connectedFor(GuestStatus(VmPhase.Stopped, boots = false), null))
        assertNull("the phone's", connectedFor(GuestStatus(VmPhase.Running("nixos"), boots = true), 12 * 60_000L))
    }
}
