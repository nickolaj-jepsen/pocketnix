package dev.nickolaj.pocketnix.ui

import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.provider.Settings as AndroidSettings
import android.util.Log
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemGestures
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.nickolaj.pocketnix.KnobRegistry
import dev.nickolaj.pocketnix.KnobRow
import dev.nickolaj.pocketnix.SettingsPlace
import dev.nickolaj.pocketnix.SettingsSection
import dev.nickolaj.pocketnix.Verdict
import dev.nickolaj.pocketnix.Vm
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.agent.serves
import dev.nickolaj.pocketnix.core.Knob
import dev.nickolaj.pocketnix.core.KnobScope
import dev.nickolaj.pocketnix.core.KnobType
import dev.nickolaj.pocketnix.core.KnobValues
import dev.nickolaj.pocketnix.coreui.FullScreenSheet
import dev.nickolaj.pocketnix.coreui.SectionCard
import dev.nickolaj.pocketnix.coreui.SheetLinkRow
import dev.nickolaj.pocketnix.coreui.chevronGlyph
import dev.nickolaj.pocketnix.coreui.minusGlyph
import dev.nickolaj.pocketnix.coreui.plusGlyph
import dev.nickolaj.pocketnix.engine.MemoryLimit
import dev.nickolaj.pocketnix.hostfs.SharedFoldersDialog
import dev.nickolaj.pocketnix.inBounds
import dev.nickolaj.pocketnix.ofType
import dev.nickolaj.pocketnix.shown
import dev.nickolaj.pocketnix.terminal.TextSize
import dev.nickolaj.pocketnix.ui.shell.Sides
import dev.nickolaj.pocketnix.ui.shell.SystemInsets

/**
 * The app's settings and those of the host in front, full screen: the visible [Vm.settingsRows] by their [SettingsSection], and
 * what has no knob. A valid change is stored as it's made; before-boot ones apply at the next start.
 */
@Composable
fun SettingsDialog(vm: Vm, onDismiss: () -> Unit) {
    val s = vm.settings
    val context = LocalContext.current
    val capabilities by vm.active.capabilities.collectAsState()
    val guest by vm.active.guest.collectAsState()
    val inputs by s.visibilityChanges.collectAsState()
    val verdict by vm.readiness.verdict.collectAsState()
    // The guest this opened for, by its record: a switch or an edit under it takes the rows and the edits with it, so nothing typed
    // lands on another guest, and a save still reaches [s], whose flows the rest of the app follows.
    val form = remember(guest) { KnobForm(s) }
    var sharedFolders by remember { mutableStateOf(false) }
    var about by remember { mutableStateOf(false) }
    var notifies by remember { mutableStateOf(notifies(context)) }
    LifecycleResumeEffect(context) {
        notifies = notifies(context)
        onPauseOrDispose {}
    }

    FullScreenSheet("Settings", onDismiss) {
        val features = remember(guest, inputs) { s.lastFeatures }
        val place = SettingsPlace(capabilities.localDisk, features, runsVms = verdict !is Verdict.CantRunHere, backGesture = backGesture())
        val rows = remember(guest, inputs, place) { vm.settingsRows.shown(place, s::visible).groupBy { it.section } }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
            rows[SettingsSection.TERMINAL]?.let { Section("Terminal") { KnobRows(vm, it, form) } }
            Section("App") {
                SheetLinkRow("Notifications", onClick = { openNotificationSettings(context) }, detail = "Off: questions, port offers and alerts are lost".takeIf { !notifies })
                RowDivider()
                rows[SettingsSection.APP]?.let {
                    KnobRows(vm, it, form)
                    RowDivider()
                }
                SheetLinkRow("About pocketnix", onClick = { about = true })
            }
            HostSettings(vm, guest.name, rows[SettingsSection.HOST].orEmpty(), form, onFolders = { sharedFolders = true }.takeIf { showsHostFolders(place.local, features) })
            rows[SettingsSection.ADVANCED]?.let { Section("Advanced", folds = true) { KnobRows(vm, it, form) } }
            rows[SettingsSection.DEVELOPER]?.let { Section("Developer", folds = true) { KnobRows(vm, it, form) } }
        }
    }
    if (sharedFolders) SharedFoldersDialog(vm.currentSession.value.parts.hostFs, guest.name, { sharedFolders = false })
    if (about) AboutDialog(vm.features.app) { about = false }
}

/** The section of host [name], the one in front: its [rows], and its shared folders where [onFolders] opens them. */
@Composable
private fun HostSettings(vm: Vm, name: String, rows: List<KnobRow<*>>, form: KnobForm, onFolders: (() -> Unit)?) {
    if (rows.isEmpty() && onFolders == null) return
    val state by vm.state.collectAsState()
    Section(name) {
        KnobRows(vm, rows, form, hostUp = state.up())
        if (rows.isNotEmpty() && onFolders != null) RowDivider()
        if (onFolders != null) SheetLinkRow("Shared folders", onClick = onFolders)
    }
}

/** Whether Android shows the app's notifications. */
private fun notifies(context: Context): Boolean = context.getSystemService(NotificationManager::class.java).areNotificationsEnabled()

private fun openNotificationSettings(context: Context) {
    val page = Intent(AndroidSettings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(AndroidSettings.EXTRA_APP_PACKAGE, context.packageName)
    runCatching { context.startActivity(page) }.onFailure { Log.w("Settings", "no notification settings: ${it.message}") }
}

/** Whether Android's Back is a swipe from the sides, as the shell tells it. */
@Composable
private fun backGesture(): Boolean {
    val gestures = WindowInsets.systemGestures
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    return SystemInsets(systemGestures = Sides(left = gestures.getLeft(density, direction), right = gestures.getRight(density, direction))).backGesture
}

/** What [row] says under its label, on a host that is [up] or not. */
internal fun rowDetail(row: KnobRow<*>, up: Boolean): String? = row.detail ?: "Applies after a reboot or the next start".takeIf { up && row.knob.scope == KnobScope.BEFORE_BOOT }

/** The memory slider's step; a value set otherwise (`ControlActivity`'s extra) keeps its place between steps. */
internal const val MEMORY_STEP_MIB = 256

/** The memory slider's bounds: [range]'s start up to the phone's RAM where it's known, never cutting off [current]. */
internal fun memorySliderRange(range: IntRange, phoneMib: Long?, current: Int?): IntRange {
    val top = phoneMib?.let { (it / MEMORY_STEP_MIB * MEMORY_STEP_MIB).toInt().coerceIn(range.first, range.last) } ?: range.last
    return range.first..maxOf(top, (current ?: range.first).coerceIn(range.first, range.last))
}

/** [raw] on [bounds]' grid of [MEMORY_STEP_MIB] from its start, inside it. */
internal fun snapMemory(raw: Float, bounds: IntRange): Int {
    val steps = Math.round((raw - bounds.first) / MEMORY_STEP_MIB)
    return (bounds.first + steps * MEMORY_STEP_MIB).coerceIn(bounds.first, bounds.last)
}

private fun phoneRamMib(context: Context): Long? = runCatching {
    ActivityManager.MemoryInfo().also { context.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }.totalMem shr 20
}.getOrNull()

@Composable
private fun Section(title: String, folds: Boolean = false, rows: @Composable ColumnScope.() -> Unit) {
    var open by rememberSaveable { mutableStateOf(!folds) }
    SectionHeader(title, foldable = folds, open = open) { open = !open }
    if (open) SectionCard(content = rows)
}

@Composable
private fun SectionHeader(title: String, foldable: Boolean, open: Boolean, onToggle: () -> Unit) {
    val primary = MaterialTheme.colorScheme.primary
    val base = Modifier.fillMaxWidth().padding(top = 20.dp, bottom = 6.dp).clip(RoundedCornerShape(8.dp))
    Row(
        (if (foldable) base.clickable(onClickLabel = if (open) "Fold" else "Unfold", onClick = onToggle) else base)
            .padding(horizontal = 4.dp, vertical = 4.dp)
            .semantics(mergeDescendants = true) {
                heading()
                if (foldable) stateDescription = if (open) "Expanded" else "Collapsed"
            },
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, style = MaterialTheme.typography.titleSmall, color = primary, modifier = Modifier.weight(1f))
        if (foldable) {
            Canvas(Modifier.size(18.dp)) { chevronGlyph(primary, if (open) 180f else 90f) }
        }
    }
}

@Composable
private fun RowDivider() = HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

/** [rows], each stored in [form]'s values as it changes; [hostUp] while what they are about runs. */
@Composable
private fun KnobRows(vm: Vm, rows: List<KnobRow<*>>, form: KnobForm, hostUp: Boolean = false) {
    rows.forEachIndexed { idx, row ->
        if (idx > 0) RowDivider()
        val detail = rowDetail(row, hostUp)
        val field = form.field(row)
        val change = { v: Any ->
            form.edit(row, v)
            form.save(listOf(row))
        }
        when {
            row.knob === KnobRegistry.textSize -> TextSizeRow(row.label, vm.settings)
            row.knob === KnobRegistry.memoryMb -> MemorySlider(row, detail, field as String, { vm.active.local.memoryBesideRamMib }, change)
            else -> Field(row, detail, field, change)
        }
    }
}

/** A row's words: [detail] is the smaller line under [label]. */
@Composable
private fun RowLabel(label: String, detail: String?, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(label, style = MaterialTheme.typography.bodyLarge)
        if (detail != null) Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Follows the stored size rather than a form's edit, as a pinch changes it too. */
@Composable
private fun TextSizeRow(label: String, values: KnobValues) {
    val stored by remember(values) { values.flow(KnobRegistry.textSize) }.collectAsState()
    val density = LocalDensity.current.density
    val smaller = TextSize.stepped(stored, -1, density)
    val larger = TextSize.stepped(stored, 1, density)
    val store = { size: Int -> values[KnobRegistry.textSize] = size }
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        RowLabel(label, null, Modifier.weight(1f))
        // Not after the buttons, which would move from under a finger as it comes.
        if (!TextSize.isDefault(stored, density)) TextButton(onClick = { store(0) }, Modifier.semantics { contentDescription = "Default text size" }) { Text("Default") }
        IconButton(onClick = { smaller?.let(store) }, Modifier.semantics { contentDescription = "Smaller text" }, enabled = smaller != null) {
            val color = LocalContentColor.current
            Canvas(Modifier.size(24.dp)) { minusGlyph(color) }
        }
        Text(
            "${TextSize.dp(stored, density)}",
            Modifier.widthIn(min = 24.dp).semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            textAlign = TextAlign.Center
        )
        IconButton(onClick = { larger?.let(store) }, Modifier.semantics { contentDescription = "Larger text" }, enabled = larger != null) {
            val color = LocalContentColor.current
            Canvas(Modifier.size(24.dp)) { plusGlyph(color) }
        }
    }
}

/** [besideRamMib] is what the VM's process holds beside its memory. */
@Composable
private fun MemorySlider(row: KnobRow<*>, detail: String?, field: String, besideRamMib: () -> Int, onChange: (Any) -> Unit) {
    val range = row.knob.range ?: return Field(row, detail, field, onChange)
    val context = LocalContext.current
    val limit = remember { MemoryLimit.read(context) }
    val phoneMib = remember { phoneRamMib(context) }
    val current = field.toIntOrNull()
    val bounds = remember(range, phoneMib, current) { memorySliderRange(range, phoneMib, current) }
    val value = (current ?: bounds.first).coerceIn(bounds.first, bounds.last)
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            RowLabel(row.label, detail, Modifier.weight(1f))
            Text("$value MB", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        }
        Slider(
            value = value.toFloat(),
            onValueChange = { raw -> snapMemory(raw, bounds).takeIf { it != value }?.let { onChange(it.toString()) } },
            valueRange = bounds.first.toFloat()..bounds.last.toFloat(),
            modifier = Modifier.semantics {
                contentDescription = row.label
                stateDescription = "$value megabytes"
            }
        )
        limit?.warning(value, besideRamMib())?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
    }
}

/**
 * Whether shared folders can be offered: a local guest gets them as asked, an old
 * agent saying why not; a remote's agent runs as a user, so only its own [features] map (the last seen) can promise them.
 */
internal fun showsHostFolders(local: Boolean, features: Map<String, Int>?): Boolean = local || features?.serves(Wire.FEATURE_HOST_FS) == true

/**
 * The dialog's fields: each row's as edited, else as stored, so the rows may
 * change under it (the capabilities or the agent's features did) without
 * losing what was typed.
 */
internal class KnobForm(private val values: KnobValues) {
    private val edits = mutableStateMapOf<Knob<*>, Any>()

    /** [row]'s editable form: a Boolean for a switch, else the text. */
    fun field(row: KnobRow<*>): Any = edits[row.knob] ?: row.field(values)

    fun edit(row: KnobRow<*>, field: Any) {
        edits[row.knob] = field
    }

    /** Whether every one of [rows] holds a value its knob takes. */
    fun valid(rows: List<KnobRow<*>>): Boolean = rows.all { it.value(field(it)) != null }

    /** Stores [rows]' valid values that changed. */
    fun save(rows: List<KnobRow<*>>) = rows.forEach { it.save(values, field(it)) }
}

/** The row's editable form: a Boolean for a switch, else the text. */
private fun <T : Any> KnobRow<T>.field(values: KnobValues): Any {
    val v = values[knob]
    return when {
        toggle != null -> v == toggle.first
        knob.type == KnobType.BOOL -> v
        else -> v.toString()
    }
}

/** What [field] stores, null while it's invalid. */
private fun <T : Any> KnobRow<T>.value(field: Any): T? {
    val raw: Any? = when {
        toggle != null -> return if (field == true) toggle.first else toggle.second
        knob.type == KnobType.INT -> (field as String).toIntOrNull()
        field is String -> field.trim()
        else -> field
    }
    return raw?.let(knob::ofType)?.takeIf(knob::inBounds)
}

private fun <T : Any> KnobRow<T>.save(values: KnobValues, field: Any) {
    val v = value(field) ?: return
    if (v != values[knob]) values[knob] = v
}

@Composable
private fun Field(row: KnobRow<*>, detail: String?, field: Any, onChange: (Any) -> Unit) {
    when {
        field is Boolean -> Toggle(row.label, detail, field, onChange)

        row.knob.type == KnobType.ENUM -> Choices(row.label, detail, row.knob.values, field as String, row.choiceLabels, onChange)

        row.knob.type == KnobType.INT -> NumberField(row.label, detail, field as String, row.value(field) == null, row.knob.range, onChange)

        else -> OutlinedTextField(
            field as String,
            onChange,
            label = { Text(row.label) },
            singleLine = true,
            supportingText = detail?.let { { Text(it) } },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)
        )
    }
}

/** What a choice of an [KnobType.ENUM] says: [labels]' entry, else the id, capitalised. */
internal fun choiceLabel(id: String, labels: Map<String, String>): String = labels[id] ?: id.replaceFirstChar(Char::uppercase)

@Composable
private fun Choices(label: String, detail: String?, values: List<String>, selected: String, labels: Map<String, String>, onChange: (Any) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        RowLabel(label, detail)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            values.forEachIndexed { i, v ->
                SegmentedButton(
                    selected = v == selected,
                    onClick = { onChange(v) },
                    shape = SegmentedButtonDefaults.itemShape(i, values.size)
                ) { Text(choiceLabel(v, labels)) }
            }
        }
    }
}

@Composable
private fun NumberField(label: String, detail: String?, value: String, invalid: Boolean, range: IntRange?, onChange: (String) -> Unit) {
    OutlinedTextField(
        value,
        { v -> onChange(v.filter(Char::isDigit).take(9)) },
        label = { Text(label) },
        singleLine = true,
        isError = invalid,
        supportingText = (if (invalid && range != null) "${range.first}–${range.last}" else detail)?.let { { Text(it) } },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)
    )
}

@Composable
private fun Toggle(label: String, detail: String?, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .toggleable(value, role = Role.Switch, onValueChange = onChange)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        Arrangement.spacedBy(16.dp),
        Alignment.CenterVertically
    ) {
        RowLabel(label, detail, Modifier.weight(1f))
        Switch(value, onCheckedChange = null)
    }
}
