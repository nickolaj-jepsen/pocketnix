package dev.nickolaj.pocketnix.ui

import android.app.ActivityManager
import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import dev.nickolaj.pocketnix.KnobRegistry
import dev.nickolaj.pocketnix.KnobRow
import dev.nickolaj.pocketnix.Vm
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.agent.serves
import dev.nickolaj.pocketnix.core.Knob
import dev.nickolaj.pocketnix.core.KnobScope
import dev.nickolaj.pocketnix.core.KnobType
import dev.nickolaj.pocketnix.core.KnobValues
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.engine.MemoryLimit
import dev.nickolaj.pocketnix.hostfs.SharedFoldersDialog
import dev.nickolaj.pocketnix.inBounds
import dev.nickolaj.pocketnix.ofType
import dev.nickolaj.pocketnix.shown

/**
 * The visible [Vm.settingsRows], full screen, in [SettingsSection]s. A valid
 * change is stored as it's made; before-boot ones apply at the next start.
 */
@Composable
fun SettingsDialog(vm: Vm, onDismiss: () -> Unit) {
    val s = vm.settings
    val capabilities by vm.active.capabilities.collectAsState()
    val local = capabilities.localDisk
    val guest by vm.active.guest.collectAsState()
    val inputs by s.visibilityChanges.collectAsState()
    val rows = remember(local, inputs) { vm.settingsRows.shown(local, s::visible) }
    // The guest this opened for, by its record: a switch or an edit under it takes the rows and the edits with it, so nothing typed
    // lands on another guest, and a save still reaches [s], whose flows the rest of the app follows.
    val form = remember(guest) { KnobForm(s) }
    val showFolders = remember(local, inputs) { showsHostFolders(local, s.lastFeatures) }
    var sharedFolders by remember { mutableStateOf(false) }
    var about by remember { mutableStateOf(false) }
    var developerOpen by rememberSaveable { mutableStateOf(false) }
    val state by vm.state.collectAsState()
    val stopped = state == VmState.Stopped || state is VmState.Failed
    val context = LocalContext.current
    // Android's limit is on this process, which holds only a local VM.
    val limit = remember(local) { if (local) MemoryLimit.read(context) else null }
    val phoneMib = remember { phoneRamMib(context) }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        FullScreenWindow()
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().wrapContentWidth().widthIn(max = 600.dp).fillMaxWidth()) {
                Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (local) "VM settings" else "${guest.name} settings",
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.weight(1f).semantics { heading() }
                    )
                    TextButton(onClick = onDismiss) { Text("Done") }
                }
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
                    for (section in SettingsSection.entries) {
                        val shown = rows.filter { settingsSection(it) == section }
                        val folders = section == SettingsSection.GUEST && showFolders
                        if (shown.isEmpty() && !folders) continue
                        val folded = section == SettingsSection.DEVELOPER && !developerOpen
                        SectionHeader(
                            if (section == SettingsSection.GUEST && !local) guest.name else section.title,
                            foldable = section == SettingsSection.DEVELOPER,
                            open = !folded
                        ) { developerOpen = !developerOpen }
                        if (folded) continue
                        if (section == SettingsSection.GUEST && local && !stopped && shown.any { it.knob.scope == KnobScope.BEFORE_BOOT }) {
                            Text("Changes here apply when the VM next starts or the guest reboots.", style = MaterialTheme.typography.bodySmall)
                        }
                        for (row in shown) {
                            val field = form.field(row)
                            val change = { v: Any ->
                                form.edit(row, v)
                                form.save(listOf(row))
                            }
                            if (row.knob === KnobRegistry.memoryMb) {
                                MemorySlider(row, field as String, phoneMib, limit?.let { l -> { mib: Int -> l.warning(mib, vm.active.local.memoryBesideRamMib) } }, change)
                            } else {
                                Field(row, field, change)
                            }
                        }
                        if (section == SettingsSection.APP) TextButton(onClick = { about = true }) { Text("About pocketnix") }
                        if (folders) TextButton(onClick = { sharedFolders = true }) { Text("Android folders in the guest…") }
                    }
                }
            }
        }
    }
    if (sharedFolders) SharedFoldersDialog { sharedFolders = false }
    if (about) AboutDialog(vm.features.app) { about = false }
}

/** Makes the dialog around it look like a screen of its own: nothing dimmed behind it, and the system bars' icons in the theme's colour. */
@Composable
private fun FullScreenWindow() {
    val view = LocalView.current
    val light = MaterialTheme.colorScheme.surface.luminance() > 0.5f
    SideEffect {
        val window = (view.parent as? DialogWindowProvider)?.window ?: return@SideEffect
        window.setDimAmount(0f)
        WindowCompat.getInsetsController(window, view).apply {
            isAppearanceLightStatusBars = light
            isAppearanceLightNavigationBars = light
        }
    }
}

/** Where the settings show a row, in this order. */
internal enum class SettingsSection(val title: String) {
    /** The active guest's own values ([Knob.perGuest]). */
    GUEST("This VM"),
    APP("App"),
    DEVELOPER("Developer")
}

internal fun settingsSection(row: KnobRow<*>): SettingsSection = when {
    row.developer -> SettingsSection.DEVELOPER
    row.knob.perGuest -> SettingsSection.GUEST
    else -> SettingsSection.APP
}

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
private fun SectionHeader(title: String, foldable: Boolean, open: Boolean, onToggle: () -> Unit) {
    val base = Modifier.fillMaxWidth().padding(top = 20.dp, bottom = 4.dp)
    Text(
        if (foldable) "${if (open) "▾" else "▸"} $title" else title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = (if (foldable) base.clickable(onClickLabel = if (open) "Fold" else "Unfold", onClick = onToggle) else base).semantics {
            heading()
            if (foldable) stateDescription = if (open) "Expanded" else "Collapsed"
        }
    )
}

@Composable
private fun MemorySlider(row: KnobRow<*>, field: String, phoneMib: Long?, warning: ((Int) -> String?)?, onChange: (Any) -> Unit) {
    val range = row.knob.range ?: return Field(row, field, onChange)
    val current = field.toIntOrNull()
    val bounds = remember(range, phoneMib, current) { memorySliderRange(range, phoneMib, current) }
    val value = (current ?: bounds.first).coerceIn(bounds.first, bounds.last)
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(row.label, Modifier.weight(1f))
            Text("$value MB", style = MaterialTheme.typography.bodyMedium)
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
        warning?.invoke(value)?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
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
private fun Field(row: KnobRow<*>, field: Any, onChange: (Any) -> Unit) {
    when {
        field is Boolean -> Toggle(row.label, field, onChange)
        row.knob.type == KnobType.ENUM -> Choices(row.label, row.knob.values, field as String, row.choiceLabels, onChange)
        row.knob.type == KnobType.INT -> NumberField(row.label, field as String, row.value(field) == null, row.knob.range, onChange)
        else -> OutlinedTextField(field as String, onChange, label = { Text(row.label) }, singleLine = true, modifier = Modifier.fillMaxWidth())
    }
}

/** What a choice of an [KnobType.ENUM] says: [labels]' entry, else the id, capitalised. */
internal fun choiceLabel(id: String, labels: Map<String, String>): String = labels[id] ?: id.replaceFirstChar(Char::uppercase)

@Composable
private fun Choices(label: String, values: List<String>, selected: String, labels: Map<String, String>, onChange: (Any) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label)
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
private fun NumberField(label: String, value: String, invalid: Boolean, range: IntRange?, onChange: (String) -> Unit) {
    OutlinedTextField(
        value,
        { v -> onChange(v.filter(Char::isDigit).take(9)) },
        label = { Text(label) },
        singleLine = true,
        isError = invalid,
        supportingText = if (invalid && range != null) ({ Text("${range.first}–${range.last}") }) else null,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
    )
}

@Composable
private fun Toggle(label: String, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).toggleable(value, role = Role.Switch, onValueChange = onChange),
        Arrangement.spacedBy(16.dp),
        Alignment.CenterVertically
    ) {
        Text(label, Modifier.weight(1f))
        Switch(value, onCheckedChange = null)
    }
}
