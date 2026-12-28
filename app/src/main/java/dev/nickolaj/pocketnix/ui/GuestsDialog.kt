package dev.nickolaj.pocketnix.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import dev.nickolaj.pocketnix.BuildConfig
import dev.nickolaj.pocketnix.Verdict
import dev.nickolaj.pocketnix.Vm
import dev.nickolaj.pocketnix.WatchState
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.GuestStore
import dev.nickolaj.pocketnix.core.Light
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.WorkspaceSummary
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.ConfirmDialog
import dev.nickolaj.pocketnix.coreui.CopyButton
import dev.nickolaj.pocketnix.coreui.FullScreenSheet
import dev.nickolaj.pocketnix.coreui.Glyph
import dev.nickolaj.pocketnix.coreui.checkGlyph
import dev.nickolaj.pocketnix.coreui.menuGlyph
import dev.nickolaj.pocketnix.coreui.powerGlyph
import dev.nickolaj.pocketnix.gui.switchEnds
import dev.nickolaj.pocketnix.ui.shell.StatusDot
import dev.nickolaj.pocketnix.ui.shell.workspaceSubtitle

private const val MAX_PORT = 65_535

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
            Button(onClick = onConnect) { Text("Connect to a machine") }
        } else {
            TextButton(onClick = onConnect) { Text("Or connect to a machine") }
        }
    }
}

/** Adds an ssh machine and goes to it, then [onGone]; while the app can't leave its host, it only adds it. */
@Composable
internal fun AddMachineDialog(vm: Vm, onDismiss: () -> Unit, onGone: () -> Unit = {}) {
    val confirm = if (vm.switchBlocked() == null) "Connect" else "Add"
    GuestForm(vm, "Add a machine", GuestStore.sshRecord("", GuestStore.SSH_PORT, "").copy(name = ""), confirm, adding = true, onDismiss = onDismiss) { edited ->
        if (vm.activate(vm.active.addMachine(asNewMachine(edited)).id)) onGone()
    }
}

/** [edited], a filled-in add form, under the id its address gives it. */
private fun asNewMachine(edited: GuestRecord): GuestRecord.Remote = (edited as GuestRecord.Remote).let { it.copy(id = GuestStore.idFrom(it.host)) }

/** Hosts sheet: tap a host to switch immediately, see live status across all hosts, connect/disconnect, edit, watch, or remove. */
@Composable
fun GuestsDialog(vm: Vm, onDismiss: () -> Unit) {
    val guests by vm.hosts.collectAsState()
    val active by vm.active.guest.collectAsState()
    val workspaces by vm.workspaces.collectAsState()
    val watchStates by vm.watches.states.collectAsState()
    var removing by remember { mutableStateOf<GuestRecord.Remote?>(null) }
    var editing by remember { mutableStateOf<GuestRecord?>(null) }
    var adding by remember { mutableStateOf(false) }
    var addingTcp by remember { mutableStateOf(false) }
    val blocked = vm.switchBlocked()
    val removeFailed by vm.active.removeFailed.collectAsState()
    val colors = MaterialTheme.colorScheme
    val vmVerdict by vm.readiness.local.collectAsState()
    LaunchedEffect(vm) { vm.readiness.checkLocal() }
    val summaryById = remember(workspaces) { workspaces.associateBy { it.id } }

    FullScreenSheet("Hosts", onDismiss) {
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
                HostCard(
                    vm = vm,
                    guest = g,
                    summary = summaryById[g.id],
                    watchState = watchStates[g.id],
                    focused = g.id == active.id,
                    switchEnabled = blocked == null,
                    canStart = g is GuestRecord.Remote || vmVerdict !is Verdict.CantRunHere,
                    onSelect = {
                        vm.activate(g.id)
                        onDismiss()
                    },
                    onTogglePower = { up ->
                        if (up) {
                            vm.appUi.askStop(g.id)
                        } else if (vm.appUi.startOrGo(g.id)) {
                            onDismiss()
                        }
                    },
                    onEdit = { editing = g },
                    onRemove = { if (g is GuestRecord.Remote) removing = g }
                )
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { adding = true }) { Text("Add a machine") }
                if (BuildConfig.DEBUG) OutlinedButton(onClick = { addingTcp = true }) { Text("Add TCP agent") }
            }
        }
    }

    removing?.let { g ->
        val ends = if (summaryById[g.id]?.connected == true || g.id == active.id) " ${switchEnds(g)}" else ""
        ConfirmDialog(
            "Remove ${g.name}? Its settings and files on this phone go; the machine isn't touched.$ends",
            onDismiss = { removing = null },
            confirmLabel = "Remove",
            destructive = true
        ) { vm.active.remove(g.id) }
    }
    editing?.let { g ->
        val rename = g is GuestRecord.Local
        GuestForm(vm, "${if (rename) "Rename" else "Edit"} ${g.name}", g, if (rename) "Rename" else "Save", onDismiss = { editing = null }) { vm.active.edit(it) }
    }
    if (adding) AddMachineDialog(vm, onDismiss = { adding = false }, onGone = onDismiss)
    if (addingTcp) {
        GuestForm(vm, "Add TCP agent", GuestStore.tcpRecord("10.0.2.2", Wire.CONTROL_PORT.toInt()).copy(name = ""), "Add", onDismiss = { addingTcp = false }) { edited ->
            val r = edited as GuestRecord.Remote
            vm.active.add(r.copy(id = GuestStore.tcpRecord(r.host, r.port).id))
        }
    }
}

@Composable
private fun HostCard(
    vm: Vm,
    guest: GuestRecord,
    summary: WorkspaceSummary?,
    watchState: WatchState?,
    focused: Boolean,
    switchEnabled: Boolean,
    canStart: Boolean,
    onSelect: () -> Unit,
    onTogglePower: (currentlyUp: Boolean) -> Unit,
    onEdit: () -> Unit,
    onRemove: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val up = summary?.connected == true
    var sessions by remember(guest.id) { mutableStateOf<List<String>?>(null) }
    LaunchedEffect(guest.id, watchState == WatchState.Up) {
        sessions = if (!up && watchState == WatchState.Up) vm.watches.sessions(guest.id) else null
    }
    var menuOpen by remember { mutableStateOf(false) }

    val statusLine = hostStatusLine(guest, summary, watchState, sessions)
    val container = if (focused) colors.secondaryContainer else colors.surfaceContainerHigh

    Surface(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable(enabled = switchEnabled, role = Role.Button, onClickLabel = "Switch to ${guest.name}") { guard("hosts: select ${guest.id}", onSelect) },
        shape = RoundedCornerShape(16.dp),
        color = container
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            StatusDot(summary?.status?.light ?: Light.OFF, sizeDp = 10)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(guest.name, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (focused) {
                        Surface(shape = RoundedCornerShape(8.dp), color = colors.primary) {
                            Text("Current", Modifier.padding(horizontal = 6.dp, vertical = 1.dp), color = colors.onPrimary, fontSize = 10.sp, fontWeight = FontWeight.Medium)
                        }
                    }
                    if ((summary?.attention ?: 0) > 0 && !focused) {
                        Box(Modifier.size(7.dp).background(colors.primary, CircleShape))
                    }
                }
                Text(statusLine, color = colors.onSurfaceVariant, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(guestDetail(guest), color = colors.onSurfaceVariant.copy(alpha = 0.8f), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (up) {
                val stopLabel = if (guest is GuestRecord.Local) "Stop ${guest.name}" else "Disconnect ${guest.name}"
                IconButton(
                    onClick = { guard("hosts: power ${guest.id}") { onTogglePower(true) } },
                    modifier = Modifier.semantics { contentDescription = stopLabel }
                ) {
                    Glyph { powerGlyph(it) }
                }
            }
            startLabel(guest, up, canStart)?.let { label ->
                TextButton(
                    onClick = { guard("hosts: power ${guest.id}") { onTogglePower(false) } },
                    modifier = Modifier.semantics { contentDescription = "$label ${guest.name}" }
                ) {
                    Text(label)
                }
            }
            Box {
                IconButton(
                    onClick = { menuOpen = true },
                    modifier = Modifier.semantics { contentDescription = "Options for ${guest.name}" }
                ) {
                    Glyph { menuGlyph(it) }
                }
                DropdownMenu(menuOpen, { menuOpen = false }) {
                    if (guest is GuestRecord.Remote) {
                        DropdownMenuItem(
                            text = { Text("Notifications while disconnected") },
                            modifier = Modifier.semantics { toggleableState = ToggleableState(guest.watch) },
                            trailingIcon = if (guest.watch) {
                                { Canvas(Modifier.size(20.dp)) { checkGlyph(colors.primary) } }
                            } else {
                                null
                            },
                            onClick = {
                                menuOpen = false
                                guard("hosts: watch ${guest.id}") { vm.active.setWatch(guest.id, !guest.watch) }
                            }
                        )
                    }
                    DropdownMenuItem(
                        text = { Text(if (guest is GuestRecord.Local) "Rename" else "Edit") },
                        onClick = {
                            menuOpen = false
                            onEdit()
                        }
                    )
                    if (guest is GuestRecord.Remote) {
                        HorizontalDivider()
                        DropdownMenuItem(
                            text = { Text("Remove", color = colors.error) },
                            onClick = {
                                menuOpen = false
                                onRemove()
                            }
                        )
                    }
                }
            }
        }
    }
}

/** The button of a card that's off; null while [guest] is up, or with nothing here to start it. */
internal fun startLabel(guest: GuestRecord, up: Boolean, canStart: Boolean): String? = when {
    up || !canStart -> null
    guest is GuestRecord.Local -> "Start"
    else -> "Connect"
}

/** What a card says of [guest]: its state, and the reason or what its watch brings where there is one. */
internal fun hostStatusLine(guest: GuestRecord, summary: WorkspaceSummary?, watchState: WatchState?, sessions: List<String>?): String {
    val status = summary?.status ?: GuestStatus(VmPhase.Stopped, boots = guest is GuestRecord.Local)
    return when {
        status.withReason != status.short -> status.withReason
        summary?.connected == true -> workspaceSubtitle(summary)
        guest is GuestRecord.Remote && guest.watch -> "${status.short} · ${watchLine(watchState, sessions)}"
        else -> status.short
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

/** Why [editedGuest] has nothing of these fields, in a sentence; null once they can be stored. */
internal fun formLacks(g: GuestRecord, name: String, host: String, port: String, user: String): String? {
    if (g !is GuestRecord.Remote) return if (name.isBlank()) "Fill in a name." else null
    val noUser = g.transport == GuestRecord.Transport.SSH && user.isBlank()
    return when {
        host.isBlank() && noUser -> "Fill in the address and the user."
        host.isBlank() -> "Fill in the address."
        noUser -> "Fill in the user."
        port.toIntOrNull() !in 1..MAX_PORT -> "The port is a number from 1 to $MAX_PORT."
        editedGuest(g, name, host, port, user, "") == null -> "ssh can't use that address or user."
        else -> null
    }
}

/** [g]'s fields, stored by the button [confirm]; [adding] a machine leaves out what only an unusual one needs set, and takes none that is there already. */
@Composable
private fun GuestForm(vm: Vm, title: String, g: GuestRecord, confirm: String, adding: Boolean = false, onDismiss: () -> Unit, onDone: (GuestRecord) -> Unit) {
    val remote = g as? GuestRecord.Remote
    var name by remember { mutableStateOf(g.name) }
    var host by remember { mutableStateOf(remote?.host.orEmpty()) }
    var port by remember { mutableStateOf(remote?.port?.toString().orEmpty()) }
    var user by remember { mutableStateOf(remote?.user.orEmpty()) }
    var socket by remember { mutableStateOf(remote?.socketPath.orEmpty()) }
    val edited = editedGuest(g, name, host, port, user, socket)
    val known = (edited as? GuestRecord.Remote)?.takeIf { adding }?.let(vm.active::knownMachine)
    AlertDialog(
        onDismissRequest = onDismiss,
        // The platform would leave the buttons under the keyboard.
        modifier = Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp).wrapContentSize(),
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val ssh = remote?.transport == GuestRecord.Transport.SSH
                    if (remote != null) {
                        OutlinedTextField(host, { host = it }, label = { Text("Address") }, singleLine = true, keyboardOptions = ADDRESS_KEYBOARD, modifier = Modifier.fillMaxWidth())
                        if (ssh) OutlinedTextField(user, { user = it }, label = { Text("User") }, singleLine = true, keyboardOptions = ADDRESS_KEYBOARD, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(
                            port,
                            { v -> port = v.filter(Char::isDigit).take(5) },
                            label = { Text("Port") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    OutlinedTextField(name, { name = it }, label = { Text(if (remote != null) "Name (optional)" else "Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    if (ssh) {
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
                val why = known?.let { "Already in Hosts as ${it.name}." } ?: formLacks(g, name, host, port, user)
                if (why != null) Text(why, style = MaterialTheme.typography.bodySmall, color = if (known != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = {
            TextButton(enabled = edited != null && known == null, onClick = {
                edited?.let(onDone)
                onDismiss()
            }) { Text(confirm) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
