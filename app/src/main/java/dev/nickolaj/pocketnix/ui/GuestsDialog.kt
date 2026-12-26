package dev.nickolaj.pocketnix.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.nickolaj.pocketnix.BuildConfig
import dev.nickolaj.pocketnix.Vm
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStore
import dev.nickolaj.pocketnix.coreui.ConfirmDialog
import dev.nickolaj.pocketnix.coreui.CopyButton
import dev.nickolaj.pocketnix.coreui.FullScreenSheet
import dev.nickolaj.pocketnix.coreui.SectionCard
import dev.nickolaj.pocketnix.gui.closingWindows
import dev.nickolaj.pocketnix.gui.switchEnds

private const val MAX_PORT = 65_535
private const val CONNECT = "Connect to a machine"

// A keyboard's corrections would turn a host or user name into another one.
private val ADDRESS_KEYBOARD = KeyboardOptions(autoCorrectEnabled = false)

/** What a first screen says to reach the agent on another machine, with no VM to set up if [noLocalVm]; [onConnect] opens [AddMachineDialog]. */
@Composable
internal fun ConnectCard(noLocalVm: Boolean, onConnect: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (noLocalVm) {
            Text("This phone can't run a VM", style = MaterialTheme.typography.titleMedium)
            Text(
                "It has no Android Virtualization Framework. pocketnix can still bring you the terminals and apps of a Linux machine you can reach over ssh.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Button(onClick = onConnect) { Text(CONNECT) }
        } else {
            TextButton(onClick = onConnect) { Text("Or connect to a machine") }
        }
    }
}

/** Adds an ssh machine and goes to it: for a first screen, where no tabs can end. */
@Composable
internal fun AddMachineDialog(vm: Vm, onDismiss: () -> Unit) {
    GuestForm(vm, CONNECT, GuestStore.sshRecord("", GuestStore.SSH_PORT, "").copy(name = ""), adding = true, onDismiss = onDismiss) { edited ->
        vm.activate(vm.active.addMachine(asNewMachine(edited)).id)
    }
}

/** [edited], a filled-in add form, under the id its address gives it. */
private fun asNewMachine(edited: GuestRecord): GuestRecord.Remote = (edited as GuestRecord.Remote).let { it.copy(id = GuestStore.idFrom(it.host)) }

/** Every guest: choosing one switches to it, and each can be edited, a remote watched or removed. */
@Composable
fun GuestsDialog(vm: Vm, windowTitles: () -> List<String>, onDismiss: () -> Unit) {
    val guests by vm.guests.collectAsState()
    val active by vm.active.guest.collectAsState()
    var switching by remember { mutableStateOf<GuestRecord?>(null) }
    var removing by remember { mutableStateOf<GuestRecord.Remote?>(null) }
    var editing by remember { mutableStateOf<GuestRecord?>(null) }
    var adding by remember { mutableStateOf(false) }
    var addingTcp by remember { mutableStateOf(false) }
    val blocked = vm.switchBlocked()
    val removeFailed by vm.active.removeFailed.collectAsState()
    val colors = MaterialTheme.colorScheme

    FullScreenSheet("Guests", onDismiss) {
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            blocked?.let {
                Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp), color = colors.errorContainer) {
                    Text(it, Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium, color = colors.onErrorContainer)
                }
            }
            removeFailed?.let {
                Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp), color = colors.errorContainer) {
                    Text("${it.name} couldn't be removed. Try again.", Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium, color = colors.onErrorContainer)
                }
            }
            for (g in guests) {
                val isCurrent = g.id == active.id
                SectionCard {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable(enabled = !isCurrent && blocked == null, role = Role.RadioButton) { switching = g }
                            .padding(start = 8.dp, end = 16.dp, top = 12.dp, bottom = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(isCurrent, onClick = null, enabled = blocked == null)
                        Column(Modifier.weight(1f).padding(start = 8.dp)) {
                            Text(g.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
                            Text(guestDetail(g), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        }
                    }
                    if (g is GuestRecord.Remote) {
                        HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = colors.outlineVariant.copy(alpha = 0.45f))
                        Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                            WatchRow(vm, g, active = isCurrent)
                        }
                    }
                    HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = colors.outlineVariant.copy(alpha = 0.45f))
                    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = { editing = g }) { Text("Edit") }
                        if (g is GuestRecord.Remote) {
                            TextButton(
                                onClick = { removing = g },
                                colors = ButtonDefaults.textButtonColors(contentColor = colors.error)
                            ) { Text("Remove") }
                        }
                    }
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { adding = true }) { Text("Add a machine") }
                if (BuildConfig.DEBUG) OutlinedButton(onClick = { addingTcp = true }) { Text("Add TCP agent") }
            }
        }
    }

    switching?.let { to ->
        ConfirmDialog(
            "Switch to ${to.name}? ${switchEnds(active)} ${closingWindows(windowTitles())}".trim(),
            onDismiss = { switching = null },
            confirmLabel = "Switch"
        ) {
            vm.activate(to.id)
            onDismiss()
        }
    }
    removing?.let { g ->
        val ends = if (g.id == active.id) " ${switchEnds(g)}" else ""
        ConfirmDialog(
            "Remove ${g.name}? Its settings and files on this phone go; the machine isn't touched.$ends",
            onDismiss = { removing = null },
            confirmLabel = "Remove",
            destructive = true
        ) { vm.active.remove(g.id) }
    }
    editing?.let { g ->
        GuestForm(vm, "Edit ${g.name}", g, onDismiss = { editing = null }) { vm.active.edit(it) }
    }
    if (adding) {
        GuestForm(vm, CONNECT, GuestStore.sshRecord("", GuestStore.SSH_PORT, "").copy(name = ""), adding = true, onDismiss = { adding = false }) { edited ->
            // A setup holds up a switch, as the dialog says: the machine waits in the list.
            val added = vm.active.addMachine(asNewMachine(edited))
            if (blocked == null && added.id != active.id) switching = added
        }
    }
    if (addingTcp) {
        GuestForm(vm, "Add TCP agent", GuestStore.tcpRecord("10.0.2.2", Wire.CONTROL_PORT.toInt()).copy(name = ""), onDismiss = { addingTcp = false }) { edited ->
            val r = edited as GuestRecord.Remote
            vm.active.add(r.copy(id = GuestStore.tcpRecord(r.host, r.port).id))
        }
    }
}

/** The app's SSH key, for the machine's owner to authorize. */
@Composable
private fun AppKey(vm: Vm) {
    var line by remember { mutableStateOf<String?>(null) }
    var noKey by remember { mutableStateOf(false) }
    // Off the main thread: the Keystore may take a while.
    LaunchedEffect(Unit) {
        line = vm.sshAuthorizedLine()
        noKey = line == null
    }
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            "On the machine, add this line to that user's ~/.ssh/authorized_keys, and run the agent there: nix run github:nickolaj-jepsen/pocketnix#remote-agent, or the module the docs describe.",
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant
        )
        if (noKey) {
            Text("This phone couldn't make an SSH key.", style = MaterialTheme.typography.bodySmall, color = colors.error)
        } else {
            SelectionContainer {
                Text(
                    line ?: "…",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    modifier = Modifier.fillMaxWidth().background(colors.surfaceContainerHigh, RoundedCornerShape(10.dp)).padding(10.dp)
                )
            }
            CopyButton("Copy key", enabled = line != null, onCopy = vm.appUi::copySshKey)
        }
    }
}

private fun guestDetail(g: GuestRecord): String = when (g) {
    is GuestRecord.Local -> "The VM on this phone"
    is GuestRecord.Remote -> "${g.transport.name.lowercase()} ${if (g.user.isEmpty()) "" else "${g.user}@"}${g.host}:${g.port}"
}

/** [g] with the fields' values, null while one can't be stored. */
internal fun editedGuest(g: GuestRecord, name: String, host: String, port: String, user: String, socketPath: String): GuestRecord? {
    val n = name.trim().ifEmpty { if (g is GuestRecord.Remote) "${host.trim()}:$port" else return null }
    return when (g) {
        is GuestRecord.Local -> g.copy(name = n)

        is GuestRecord.Remote -> {
            val p = port.toIntOrNull()?.takeIf { it in 1..MAX_PORT } ?: return null
            val h = host.trim()
            val u = user.trim()
            if (h.isEmpty() || (g.transport == GuestRecord.Transport.SSH && !GuestStore.isSshAddress(h, p, u))) return null
            g.copy(name = n, host = h, port = p, user = u, socketPath = socketPath.trim())
        }
    }
}

/** [g]'s fields; [adding] a machine leaves out what only an unusual one needs set. */
@Composable
private fun GuestForm(vm: Vm, title: String, g: GuestRecord, adding: Boolean = false, onDismiss: () -> Unit, onDone: (GuestRecord) -> Unit) {
    val remote = g as? GuestRecord.Remote
    var name by remember { mutableStateOf(g.name) }
    var host by remember { mutableStateOf(remote?.host.orEmpty()) }
    var port by remember { mutableStateOf(remote?.port?.toString().orEmpty()) }
    var user by remember { mutableStateOf(remote?.user.orEmpty()) }
    var socket by remember { mutableStateOf(remote?.socketPath.orEmpty()) }
    val edited = editedGuest(g, name, host, port, user, socket)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                if (remote != null) {
                    OutlinedTextField(host, { host = it }, label = { Text("Host") }, singleLine = true, keyboardOptions = ADDRESS_KEYBOARD, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(
                        port,
                        { v -> port = v.filter(Char::isDigit).take(5) },
                        label = { Text("Port") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                if (remote?.transport == GuestRecord.Transport.SSH) {
                    OutlinedTextField(user, { user = it }, label = { Text("User") }, singleLine = true, keyboardOptions = ADDRESS_KEYBOARD, modifier = Modifier.fillMaxWidth())
                    if (!adding) {
                        OutlinedTextField(
                            socket,
                            { socket = it },
                            label = { Text("Agent socket (blank: ask the machine)") },
                            singleLine = true,
                            keyboardOptions = ADDRESS_KEYBOARD,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    AppKey(vm)
                }
            }
        },
        confirmButton = {
            TextButton(enabled = edited != null, onClick = {
                edited?.let(onDone)
                onDismiss()
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
