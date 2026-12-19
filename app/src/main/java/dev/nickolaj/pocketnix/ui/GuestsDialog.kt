package dev.nickolaj.pocketnix.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.nickolaj.pocketnix.BuildConfig
import dev.nickolaj.pocketnix.Vm
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStore
import dev.nickolaj.pocketnix.coreui.ConfirmDialog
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
            Text("It has no Android Virtualization Framework. pocketnix can still bring you the terminals and apps of a Linux machine you can reach over ssh.")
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

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Guests") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                blocked?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                removeFailed?.let { Text("${it.name} couldn't be removed. Try again.", color = MaterialTheme.colorScheme.error) }
                for (g in guests) {
                    Column {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(g.id == active.id, { if (g.id != active.id) switching = g }, enabled = blocked == null)
                            Column(Modifier.weight(1f)) {
                                Text(g.name)
                                Text(guestDetail(g), style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        if (g is GuestRecord.Remote) WatchRow(vm, g, active = g.id == active.id)
                        Row {
                            TextButton(onClick = { editing = g }) { Text("Edit") }
                            if (g is GuestRecord.Remote) TextButton(onClick = { removing = g }) { Text("Remove") }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
        dismissButton = {
            TextButton(onClick = { adding = true }) { Text("Add a machine") }
            if (BuildConfig.DEBUG) TextButton(onClick = { addingTcp = true }) { Text("Add TCP agent") }
        }
    )

    switching?.let { to ->
        ConfirmDialog("Switch to ${to.name}? ${switchEnds(active)} ${closingWindows(windowTitles())}".trim(), { switching = null }) {
            vm.activate(to.id)
            onDismiss()
        }
    }
    removing?.let { g ->
        val ends = if (g.id == active.id) " ${switchEnds(g)}" else ""
        ConfirmDialog("Remove ${g.name}? Its settings and files on this phone go; the machine isn't touched.$ends", { removing = null }) { vm.active.remove(g.id) }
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
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("On the machine, add this line to that user's ~/.ssh/authorized_keys, and run the agent there: nix run github:nickolaj-jepsen/pocketnix#remote-agent, or the module the docs describe.")
        if (noKey) {
            Text("This phone couldn't make an SSH key.", color = MaterialTheme.colorScheme.error)
        } else {
            Text(line ?: "…", fontFamily = FontFamily.Monospace, fontSize = 11.sp)
            TextButton(enabled = line != null, onClick = vm.appUi::copySshKey) { Text("Copy key") }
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
                OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true)
                if (remote != null) {
                    OutlinedTextField(host, { host = it }, label = { Text("Host") }, singleLine = true, keyboardOptions = ADDRESS_KEYBOARD)
                    OutlinedTextField(
                        port,
                        { v -> port = v.filter(Char::isDigit).take(5) },
                        label = { Text("Port") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                    )
                }
                if (remote?.transport == GuestRecord.Transport.SSH) {
                    OutlinedTextField(user, { user = it }, label = { Text("User") }, singleLine = true, keyboardOptions = ADDRESS_KEYBOARD)
                    if (!adding) OutlinedTextField(socket, { socket = it }, label = { Text("Agent socket (blank: ask the machine)") }, singleLine = true, keyboardOptions = ADDRESS_KEYBOARD)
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
