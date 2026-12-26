package dev.nickolaj.pocketnix.ui.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp
import dev.nickolaj.pocketnix.Vm
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.core.requireFeature
import dev.nickolaj.pocketnix.coreui.Glyph
import dev.nickolaj.pocketnix.coreui.terminalGlyph
import dev.nickolaj.pocketnix.gui.AppCatalog
import dev.nickolaj.pocketnix.gui.AppEntry
import dev.nickolaj.pocketnix.gui.AppTile
import dev.nickolaj.pocketnix.gui.GuiFeature
import dev.nickolaj.pocketnix.gui.LauncherSearch
import dev.nickolaj.pocketnix.gui.LauncherTile
import dev.nickolaj.pocketnix.gui.NO_MATCH
import dev.nickolaj.pocketnix.gui.TILE_ICON
import dev.nickolaj.pocketnix.gui.TILE_SHAPE
import dev.nickolaj.pocketnix.gui.goTarget
import dev.nickolaj.pocketnix.gui.matching
import dev.nickolaj.pocketnix.gui.pinApp
import dev.nickolaj.pocketnix.terminal.TerminalFeature

/** How many tiles fill the pane's row: a new terminal and the apps beside it. */
private const val TILES = 5

/** What stands under the zoomed strip: search, and a few apps. [close] ends the overview once something was opened. It starts over when it's no longer [open]. */
@Composable
internal fun OverviewPane(vm: Vm, open: Boolean, close: () -> Unit, modifier: Modifier = Modifier) {
    val currentSession by vm.currentSession.collectAsState()
    val gui = currentSession.parts.gui
    val session = gui.session
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    val latestClose by rememberUpdatedState(close)
    val status by vm.status.collectAsState()
    val revision by session.catalog.revision.collectAsState()
    var query by remember { mutableStateOf("") }
    val found = remember(session, revision, query) { session.catalog.matching(query) }
    val quick = remember(session, revision) { session.catalog.quick(TILES - 1) }

    LaunchedEffect(open) { if (!open) query = "" }

    fun opened() {
        query = ""
        guard("closing the overview") {
            vm.strip.catchUp()
            latestClose()
        }
    }

    val launch: (AppEntry, String, Boolean) -> Unit = { app, action, newWindow ->
        vm.appOpener.open(app, action, newWindow, toLauncher = true)
        opened()
    }
    val pin: (AppEntry) -> Unit = { pinApp(context, session, it) }

    CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
        Column(modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (query.isNotBlank()) {
                Box(Modifier.weight(1f, fill = false).fillMaxWidth().heightIn(min = ROW_HEIGHT), contentAlignment = Alignment.BottomStart) {
                    if (found.isEmpty()) {
                        Text(NO_MATCH, Modifier.padding(horizontal = 8.dp, vertical = 12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(TILES),
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            items(found, key = { it.id }) { app -> AppTile(session, app, launch, pin, Modifier.fillMaxWidth()) }
                        }
                    }
                }
            }
            LauncherSearch(query, { query = it }) {
                session.catalog.goTarget(query)?.let { app -> launch(app, "", false) } ?: focus.clearFocus()
            }
            if (query.isBlank()) {
                // The results take the row's height, so the strip above doesn't move while someone types.
                Box(Modifier.fillMaxWidth().heightIn(min = ROW_HEIGHT), contentAlignment = Alignment.CenterStart) {
                    Row {
                        LauncherTile("Terminal", {
                            guard("overview: new terminal") { if (vm.features.requireFeature<TerminalFeature>().openTabToType() != null) opened() }
                        }, Modifier.weight(1f), enabled = status.phase is VmPhase.Running) {
                            Box(Modifier.size(TILE_ICON).background(MaterialTheme.colorScheme.secondaryContainer, TILE_SHAPE), contentAlignment = Alignment.Center) {
                                CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSecondaryContainer) { Glyph { terminalGlyph(it) } }
                            }
                        }
                        for (app in quick) AppTile(session, app, launch, pin, Modifier.weight(1f))
                        repeat(TILES - 1 - quick.size) { Box(Modifier.weight(1f)) }
                    }
                }
            }
        }
    }
}

/** A tile's icon and its line of text. */
private val ROW_HEIGHT = 70.dp

/** The [count] apps to have at hand: the last ones opened, and then others by name. */
internal fun AppCatalog.quick(count: Int): List<AppEntry> = (recent.filter { !it.noDisplay } + matching("")).distinctBy { it.id }.take(count)
