package dev.nickolaj.pocketnix.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.nickolaj.pocketnix.GuestSession
import dev.nickolaj.pocketnix.MENU_REBOOT
import dev.nickolaj.pocketnix.SettingsPlace
import dev.nickolaj.pocketnix.SettingsSection
import dev.nickolaj.pocketnix.Verdict
import dev.nickolaj.pocketnix.Vm
import dev.nickolaj.pocketnix.core.Banner
import dev.nickolaj.pocketnix.core.BannerTone
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.Knob
import dev.nickolaj.pocketnix.core.MenuEntry
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.FullScreenSheet
import dev.nickolaj.pocketnix.coreui.SectionCard
import dev.nickolaj.pocketnix.coreui.SheetLinkRow
import dev.nickolaj.pocketnix.shown
import dev.nickolaj.pocketnix.ui.shell.StatusDot
import kotlinx.coroutines.delay

/**
 * Everything about the host of [s], whichever is in front: its state and what changes that, what it has to open, and its
 * settings, scrolled to that of [at]. All of it reads and changes this host alone.
 */
@Composable
internal fun HostPage(vm: Vm, s: GuestSession, at: Knob<*>?, onClose: () -> Unit, onBack: (() -> Unit)?) {
    val ui = vm.appUi
    val guest by s.record.collectAsState()
    val hosts by vm.guests.collectAsState()
    val gone = hosts.none { it.id == s.id }
    LaunchedEffect(gone) { if (gone) (onBack ?: onClose)() }
    // A grant or a pushed disk tells nobody.
    LaunchedEffect(vm) { vm.readiness.checkLocal() }

    val status by s.status.collectAsState()
    val state by s.state.collectAsState()
    val entries by remember(s) { ui.entriesOf(s) }.collectAsState(emptyList())
    val banners by remember(s) { ui.pageBannersOf(s) }.collectAsState(emptyList())
    val removeFailed by vm.active.removeFailed.collectAsState()
    // The entries come a moment after the page, and rows over those that stand already would push them away.
    val rows = hostSections(hostFacts(vm, s, guest, state.up(), entries), remember(s) { actionsOn(vm, s) }).takeIf { entries.isNotEmpty() }.orEmpty()
    // By the record: an edited address takes the clipboard's consent with it, and the switch as it was turned here.
    val form = remember(guest) { KnobForm(s.settings) }
    val asked = remember { BringIntoViewRequester() }
    LaunchedEffect(at, rows.isNotEmpty()) {
        if (at == null || rows.isEmpty()) return@LaunchedEffect
        // Laid out first.
        withFrameNanos {}
        asked.bringIntoView()
    }

    FullScreenSheet(guest.name, onClose, dismissLabel = "Close", onBack = onBack) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
            HostState(vm, s, guest, status, state.up(), banners, entries.firstOrNull { it.id == MENU_REBOOT })
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (b in banners) BannerLine(b)
                if (removeFailed?.id == s.id) BannerLine(Banner("app.remove-failed", "${guest.name} couldn't be removed. Try again.", tone = BannerTone.ERROR))
            }
            for (section in rows) {
                val draw: @Composable () -> Unit = {
                    section.rows.forEachIndexed { i, row ->
                        if (i > 0) RowDivider()
                        HostRowLine(vm, row, form, state.up(), Modifier.takeIf { row is HostRow.Setting && row.row.knob === at }?.bringIntoViewRequester(asked) ?: Modifier)
                    }
                }
                if (section.title != null) Section(section.title) { draw() } else SectionCard(Modifier.padding(top = 12.dp)) { draw() }
            }
        }
    }
}

@Composable
private fun hostFacts(vm: Vm, s: GuestSession, guest: GuestRecord, up: Boolean, entries: List<MenuEntry>): HostFacts {
    val capabilities by s.capabilities.collectAsState()
    val inputs by s.settings.visibilityChanges.collectAsState()
    val updates by s.control.updates.collectAsState()
    val checkpoint by vm.checkpoints.state.collectAsState()
    val jobs by vm.jobs.standing.collectAsState()
    val local by vm.readiness.local.collectAsState()
    val watches by vm.watches.states.collectAsState()
    val watch = watches[s.id].let { watchDetail(it, watchedSessions(vm, s.id, it, up)) }.takeIf { !up && (guest as? GuestRecord.Remote)?.watch == true }
    val features = remember(s, inputs) { s.settings.lastFeatures }
    val place = SettingsPlace(capabilities.localDisk, features, runsVms = local !is Verdict.CantRunHere, allCores = capabilities.allCores)
    val settings = remember(s, inputs, place) { vm.settingsRows(s).filter { it.section == SettingsSection.HOST }.shown(place, s.settings::visible) }
    return HostFacts(guest, entries, settings, updates, checkpoint, jobs, watch, showsHostFolders(place), vm.active.connectedBy(s.id))
}

private fun actionsOn(vm: Vm, s: GuestSession): HostActions = HostActions(
    folders = { vm.appUi.showFolders(s) },
    edit = { vm.appUi.showEdit(s) },
    remove = { vm.appUi.askRemove(s) },
    watch = { vm.active.setWatch(s.id, it) },
    allowJobs = vm.appUi::askForBattery
)

/** The state of [guest] and the buttons that change it, but for what the [banners] under it offer. */
@Composable
private fun HostState(vm: Vm, s: GuestSession, guest: GuestRecord, status: GuestStatus, up: Boolean, banners: List<Banner>, reboot: MenuEntry?) {
    val ui = vm.appUi
    val front by vm.active.guest.collectAsState()
    val local by vm.readiness.local.collectAsState()
    val upFor by produceState<Long?>(null, status) {
        while (true) {
            value = ui.upFor(s)
            delay(UP_FOR_MS)
        }
    }
    val words = pageStatus(status)
    // Side by side as long as there's room for that.
    FlowRow(
        Modifier.fillMaxWidth().padding(vertical = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(Modifier.align(Alignment.CenterVertically).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            StatusDot(status.light, sizeDp = 10)
            Text(
                words,
                Modifier.weight(1f, fill = false).semantics {
                    contentDescription = "${guest.name}: $words"
                    liveRegion = LiveRegionMode.Polite
                },
                style = MaterialTheme.typography.titleMedium
            )
            // Apart, or it would be read out at every minute.
            connectedFor(status, upFor)?.let { Text("· $it", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (front.id != s.id) Button(onClick = { guard("host: go to ${s.id}") { ui.goTo(s.id) } }) { Text("Go to ${guest.name}", maxLines = 1, overflow = TextOverflow.Ellipsis) }
            pageStart(status, up, canStart = guest is GuestRecord.Remote || local !is Verdict.CantRunHere, banners)?.let {
                OutlinedButton(onClick = { guard("host: start ${s.id}") { ui.startOrGo(s.id) } }) { Text(it) }
            }
            if (up) OutlinedButton(onClick = { guard("host: stop ${s.id}") { ui.askStop(s.id) } }, enabled = status.phase != VmPhase.Stopping) { Text(stopLabel(guest)) }
            if (reboot != null) OutlinedButton(onClick = { guard("host: reboot") { reboot.run() } }, enabled = reboot.enabled) { Text("Reboot…") }
        }
    }
}

@Composable
private fun HostRowLine(vm: Vm, row: HostRow, form: KnobForm, up: Boolean, modifier: Modifier) = Column(modifier) {
    when (row) {
        is HostRow.Setting -> KnobField(vm, row.row, form, up)
        is HostRow.Switch -> Toggle(row.label, row.detail, row.on, row.change)
        is HostRow.Fact -> RowLabel(row.label, row.detail, Modifier.semantics(mergeDescendants = true) {}.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp))
        is HostRow.Link -> SheetLinkRow(row.label, { guard("host: ${row.label}") { row.run() } }, detail = row.detail, enabled = row.enabled, opens = row.opens, destroys = row.destroys)
    }
}

/** How often the time since a machine connected is read again. */
private const val UP_FOR_MS = 10_000L
