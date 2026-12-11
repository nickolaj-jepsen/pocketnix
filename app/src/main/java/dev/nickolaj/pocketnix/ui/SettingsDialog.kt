package dev.nickolaj.pocketnix.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.nickolaj.pocketnix.KnobRegistry
import dev.nickolaj.pocketnix.KnobRow
import dev.nickolaj.pocketnix.Vm
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.agent.serves
import dev.nickolaj.pocketnix.core.GuestRam
import dev.nickolaj.pocketnix.core.Knob
import dev.nickolaj.pocketnix.core.KnobType
import dev.nickolaj.pocketnix.core.KnobValues
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.engine.MemoryLimit
import dev.nickolaj.pocketnix.hostfs.SharedFoldersDialog
import dev.nickolaj.pocketnix.inBounds
import dev.nickolaj.pocketnix.ofType
import dev.nickolaj.pocketnix.shown

/** The visible [Vm.settingsRows]; before-boot changes apply at the next start. */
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
    var licences by remember { mutableStateOf(false) }
    val state by vm.state.collectAsState()
    val stopped = state == VmState.Stopped || state is VmState.Failed
    val valid = form.valid(rows)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (local) "VM settings" else "${guest.name} settings") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!stopped && local) Text("Changes apply when the VM next starts or the guest reboots.")
                val context = LocalContext.current
                // Android's limit is on this process, which holds only a local VM.
                val limit = remember(local) { if (local) MemoryLimit.read(context) else null }
                for (row in rows) {
                    if (row.onlyWith == null || form.isOn(row.onlyWith)) {
                        val field = form.field(row)
                        val hint = if (row.knob === KnobRegistry.memoryMb) (field as String).toIntOrNull()?.let { limit?.warning(it, vm.active.local.memoryBesideRamMib) } else null
                        Field(row, field, hint = hint) { form.edit(row, it) }
                    }
                }
                if (showFolders) TextButton(onClick = { sharedFolders = true }) { Text("Android folders in the guest…") }
                TextButton(onClick = { licences = true }) { Text("Licences…") }
            }
        },
        confirmButton = {
            TextButton(enabled = valid, onClick = {
                form.save(rows)
                onDismiss()
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
    if (sharedFolders) SharedFoldersDialog { sharedFolders = false }
    if (licences) LicencesDialog { licences = false }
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

    fun isOn(knob: Knob<Boolean>): Boolean = edits[knob] as Boolean? ?: values[knob]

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
private fun Field(row: KnobRow<*>, field: Any, hint: String? = null, onChange: (Any) -> Unit) {
    when {
        field is Boolean -> Toggle(row.label, field, onChange)
        row.knob.type == KnobType.INT -> NumberField(row.label, field as String, row.value(field) == null, row.knob.range, hint, onChange)
        else -> OutlinedTextField(field as String, onChange, label = { Text(row.label) }, singleLine = true)
    }
}

@Composable
private fun NumberField(label: String, value: String, invalid: Boolean, range: IntRange?, hint: String?, onChange: (String) -> Unit) {
    OutlinedTextField(
        value,
        { v -> onChange(v.filter(Char::isDigit).take(9)) },
        label = { Text(label) },
        singleLine = true,
        isError = invalid,
        supportingText = (if (invalid && range != null) "${range.first}–${range.last}" else hint)?.let { { Text(it) } },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
    )
}

@Composable
private fun Toggle(label: String, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(value, onChange)
    }
}
