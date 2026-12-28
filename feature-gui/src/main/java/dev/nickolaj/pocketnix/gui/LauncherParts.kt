package dev.nickolaj.pocketnix.gui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.PlanAsk
import dev.nickolaj.pocketnix.coreui.PlanAskDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** The apps the launcher shows for [query], by name. */
fun AppCatalog.matching(query: String): List<AppEntry> = apps.filter { !it.noDisplay && it.matches(query) }.sortedBy { it.label.lowercase() }

/** What the keyboard's Go opens for [query]: the app the launcher shows first. Null when it finds none, and for a blank query, which finds them all. */
fun AppCatalog.goTarget(query: String): AppEntry? = if (query.isBlank()) null else matching(query).firstOrNull()

/** The picture of icon [key] as it was cached at [size] pixels; null when there's none. Reads a file. */
fun AppCatalog.picture(key: String, size: Int): Bitmap? = icon(key, size)?.let { runCatching { BitmapFactory.decodeFile(it.path) }.getOrNull() }

/** [app]'s icon at [size] pixels; null until it's read, or while there's none. [revision] is the catalog's. */
@Composable
internal fun rememberAppIcon(gui: GuiSession, app: AppEntry, size: Int, revision: Int): ImageBitmap? {
    val icon by produceState<ImageBitmap?>(null, gui, app.icon, revision) {
        value = withContext(Dispatchers.IO) { gui.catalog.picture(app.icon, size)?.asImageBitmap() }
    }
    return icon
}

/** Whether the menu needs a "New window" of its own: none of the app's actions is one, by its name or, as that may be in the guest's language, its id. */
internal val AppEntry.needsNewWindow: Boolean
    get() = actions.none { a -> listOf(a.id, a.name).any { it.filter(Char::isLetter).equals("newwindow", ignoreCase = true) } }

/** What a long press on [app] offers. */
@Composable
internal fun AppMenu(app: AppEntry, expanded: Boolean, dismiss: () -> Unit, open: (AppEntry, String, Boolean) -> Unit, pin: (AppEntry) -> Unit) {
    DropdownMenu(expanded = expanded, onDismissRequest = dismiss) {
        if (app.needsNewWindow) {
            DropdownMenuItem(text = { Text("New window") }, onClick = {
                dismiss()
                open(app, "", true)
            })
        }
        for (a in app.actions) {
            DropdownMenuItem(text = { Text(a.name.ifEmpty { a.id }) }, onClick = {
                dismiss()
                open(app, a.id, false)
            })
        }
        DropdownMenuItem(text = { Text("Add to home screen") }, onClick = {
            dismiss()
            pin(app)
        })
    }
}

/** Asks Android to add [app] to the home screen, and says when it won't. Main thread only. */
fun pinApp(context: Context, gui: GuiSession, app: AppEntry) = guard("launcher: pin ${app.id}") {
    when (gui.shortcuts.pin(app)) {
        AppShortcuts.Pin.ALREADY -> Toast.makeText(context, "${app.label} is already on the home screen", Toast.LENGTH_SHORT).show()
        AppShortcuts.Pin.UNSUPPORTED -> Toast.makeText(context, "Your home screen can't add shortcuts", Toast.LENGTH_SHORT).show()
        AppShortcuts.Pin.ASKED -> {}
    }
}

/**
 * [gui]'s runner, which stays while another guest is in front, with the question it may ask. It keeps the first [open] and
 * [runInTab] it's given, which have to be [gui]'s own: a fetch can end behind another guest.
 */
@Composable
internal fun rememberNixpkgsRunner(gui: GuiSession, guest: ManagedGuest, open: (AppEntry, String, Boolean) -> Unit, runInTab: (String) -> Unit): NixpkgsRunner {
    val runners = remember { HashMap<GuiSession, NixpkgsRunner>() }
    val runner = runners.getOrPut(gui) { NixpkgsRunner(gui, guest, open, runInTab) }
    PlanAskDialog(runner.ask)
    return runner
}

/** How [runner]'s work goes, or went until that's dismissed, while no search shows it. */
@Composable
internal fun NixpkgsStatus(runner: NixpkgsRunner, text: String) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, Modifier.weight(1f))
        if (!runner.running) TextButton({ runner.status = null }) { Text("Dismiss") }
    }
}

/** Runs nixpkgs packages ad hoc: fetched into the guest, then launched or opened in a tab. */
internal class NixpkgsRunner(val gui: GuiSession, val guest: ManagedGuest, val open: (AppEntry, String, Boolean) -> Unit, val runInTab: (String) -> Unit) {
    val ask = PlanAsk()
    var status by mutableStateOf<String?>(null)
    var running by mutableStateOf(false)

    suspend fun run(pkg: GuestPackage) {
        running = true
        status = "Fetching ${pkg.attr}…"
        try {
            var u = guest.run(pkg.attr, false)
            u.blocked?.let { plan ->
                if (ask.ask(plan)) {
                    u = guest.run(pkg.attr, true)
                } else {
                    status = null
                    return
                }
            }
            val r = u.run?.takeIf { it.pkg == pkg.attr && u.error == null }
            if (r == null) {
                status = u.error ?: "${pkg.attr} didn't fetch"
                return
            }
            val command = r.command
            if (r.apps.isEmpty() && command != null) {
                status = null
                runInTab(command)
                return
            }
            // The compositor rescans its app list when the ad-hoc profile changes.
            val entry = withTimeoutOrNull(APP_LIST_WAIT_MS) {
                gui.catalog.revision.map { gui.catalog.apps.firstOrNull { it.id in r.apps } }.filterNotNull().first()
            }
            status = if (entry == null) "${pkg.attr} is here, but its app didn't show up" else null
            entry?.let { open(it, "", false) }
        } catch (e: CancellationException) {
            // The runner outlives the results' scope, which would show this again as still going.
            status = null
            throw e
        } catch (e: Exception) {
            status = e.message ?: e.toString()
        } finally {
            running = false
        }
    }

    suspend fun keep(pkg: GuestPackage) {
        running = true
        try {
            var u = guest.keep(pkg.attr, false)
            u.blocked?.let { plan -> if (ask.ask(plan)) u = guest.keep(pkg.attr, true) else return }
            status = u.error ?: "${pkg.attr} is added"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            status = e.message ?: e.toString()
        } finally {
            running = false
        }
    }

    companion object {
        const val APP_LIST_WAIT_MS = 30_000L
    }
}

@Composable
internal fun NixpkgsResults(
    guest: ManagedGuest,
    runner: NixpkgsRunner,
    query: String,
    /** Where [runner] works: what it does ends with this. */
    scope: CoroutineScope
) {
    var all by remember(guest) { mutableStateOf<PackageSearch?>(null) }
    var failed by remember(guest) { mutableStateOf<String?>(null) }
    LaunchedEffect(guest) {
        runCatching { guest.packages() }.onSuccess { all = it }.onFailure { failed = "The package list didn't download: ${it.message}" }
    }
    val results = remember(all, query) { all?.search(query, limit = 20).orEmpty() }
    val kept by guest.kept.collectAsState(emptySet())
    Column(Modifier.fillMaxWidth().padding(top = 16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("From nixpkgs", style = MaterialTheme.typography.titleSmall)
        Text("Run fetches one for now; Add installs it for good.", style = MaterialTheme.typography.bodySmall)
        runner.status?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        failed?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (all == null && failed == null) Text("Loading the package list…", style = MaterialTheme.typography.bodySmall)
        if (all != null && results.isEmpty()) Text("Nothing in nixpkgs matches.")
        for (p in results) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("${p.attr} ${p.version}", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (p.description.isNotEmpty()) Text(p.description, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                TextButton(enabled = !runner.running, onClick = { scope.launch { runner.run(p) } }) { Text("Run") }
                if (p.attr in kept) {
                    Text("Added", Modifier.padding(horizontal = 12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)
                } else {
                    TextButton(enabled = !runner.running, onClick = { scope.launch { runner.keep(p) } }) { Text("Add") }
                }
            }
        }
    }
}

/** The launcher's line above the apps of a guest that's off. */
fun launcherOff(status: GuestStatus): String = "${status.short}. Tapping an app ${if (status.boots) "starts it" else "connects"}."

/** The launcher's words while it knows no apps of a guest that isn't up, which this phone [boots] or only connects to. */
fun noAppsYet(boots: Boolean): String = "No apps yet. They show here ${if (boots) "when the VM runs with desktop apps on" else "while you're connected, if desktop apps are on there"}."

/** The launcher's words for a guest that is up and has no apps; [packages] of nixpkgs can be searched for below them. */
fun noAppsInstalled(packages: Boolean): String = "No desktop apps are installed.${if (packages) " Search below to add one." else ""}"

/** The launcher's words for a guest that is up and has yet to say which apps it has. */
const val APPS_COMING = "Getting the list of apps…"
