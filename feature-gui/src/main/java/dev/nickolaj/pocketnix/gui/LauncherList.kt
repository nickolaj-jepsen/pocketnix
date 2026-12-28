package dev.nickolaj.pocketnix.gui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.nickolaj.pocketnix.core.UiAction
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.plusGlyph
import dev.nickolaj.pocketnix.coreui.searchGlyph
import dev.nickolaj.pocketnix.feature.gui.R

/**
 * The guest's apps one to a line, with a search field below them. [header] scrolls with the apps,
 * above them, and so does [note], which says why there are none or that they won't start, with a button for [noteAction].
 * With [packages], what nixpkgs has for the query follows them. The query goes once an app opens, or the list is no
 * longer [inFront]. [open], [pin] and [runInTab] are [gui]'s own, and run on the main thread, unguarded.
 */
@Composable
fun LauncherList(
    gui: GuiSession,
    guest: ManagedGuest,
    packages: Boolean,
    note: String?,
    noteAction: UiAction?,
    inFront: Boolean,
    open: (AppEntry, String, Boolean) -> Unit,
    pin: (AppEntry) -> Unit,
    runInTab: (String) -> Unit,
    modifier: Modifier = Modifier,
    list: LazyListState = rememberLazyListState(),
    header: @Composable () -> Unit
) {
    val revision by gui.catalog.revision.collectAsState()
    var query by rememberSaveable { mutableStateOf("") }
    // A query is never left without the field to clear it in.
    val searches = packages || query.isNotEmpty() || remember(gui, revision) { gui.catalog.apps.any { !it.noDisplay } }
    val apps = remember(gui, revision, query) { gui.catalog.matching(query) }
    val runner = rememberNixpkgsRunner(gui, guest, open, runInTab)
    // Not the results' own: opening an app scrolls those away, which would end a fetch.
    val fetching = rememberCoroutineScope()
    // What was found shows above the keyboard, whatever the header's height.
    val firstFound = if (note == null) 1 else 2
    val focus = LocalFocusManager.current
    val start = { app: AppEntry, action: String, newWindow: Boolean ->
        query = ""
        focus.clearFocus()
        open(app, action, newWindow)
    }
    LaunchedEffect(inFront) { if (!inFront) query = "" }
    LaunchedEffect(query) { list.scrollToItem(if (query.isBlank()) 0 else firstFound) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(16.dp)) {
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), list) {
            // An app's id is never empty.
            item(key = "") { Box(Modifier.padding(bottom = 16.dp)) { header() } }
            if (note != null) {
                item {
                    Column(Modifier.padding(bottom = 16.dp)) {
                        Text(note, Modifier.padding(horizontal = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        // Its own padding puts its label under the text.
                        noteAction?.let { a -> TextButton({ guard("launcher: ${a.label}") { a.run() } }, contentPadding = PaddingValues(8.dp)) { Text(a.label) } }
                    }
                }
            }
            runner.status?.takeIf { query.isBlank() }?.let { status -> item { NixpkgsStatus(runner, status) } }
            items(apps, key = { it.id }) { app -> AppRow(gui, app, revision, start, pin) }
            if (query.isNotBlank()) {
                if (packages) {
                    item { NixpkgsResults(guest, runner, query, fetching) }
                } else if (apps.isEmpty()) {
                    item { Text(NO_MATCH, Modifier.padding(horizontal = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
            }
        }
        if (searches) {
            LauncherSearch(query, { query = it }, placeholder = if (packages) "Search apps and packages" else SEARCH_APPS) {
                // What nixpkgs has isn't opened this way: that would start a download.
                gui.catalog.goTarget(query)?.let { app -> guard("launcher: open ${app.id}") { start(app, "", false) } } ?: focus.clearFocus()
            }
        }
    }
}

/** What a launcher says when no app matches the query. */
const val NO_MATCH = "No apps match."

/** The search field for the guest's apps. With [onGo], which is unguarded, the keyboard has a Go key that calls it. */
@Composable
fun LauncherSearch(query: String, onQuery: (String) -> Unit, modifier: Modifier = Modifier, placeholder: String = SEARCH_APPS, onGo: (() -> Unit)? = null) {
    val colors = MaterialTheme.colorScheme
    TextField(
        value = query,
        onValueChange = onQuery,
        placeholder = { Text(placeholder) },
        leadingIcon = { Canvas(Modifier.size(24.dp)) { searchGlyph(colors.onSurfaceVariant) } },
        trailingIcon = if (query.isEmpty()) {
            null
        } else {
            {
                IconButton({ onQuery("") }, Modifier.size(48.dp).semantics { contentDescription = "Clear the search" }) {
                    Canvas(Modifier.size(24.dp)) { rotate(45f) { plusGlyph(colors.onSurfaceVariant) } }
                }
            }
        },
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = if (onGo == null) ImeAction.Default else ImeAction.Go),
        keyboardActions = KeyboardActions(onGo = onGo?.let { go -> { go() } }),
        singleLine = true,
        shape = RoundedCornerShape(28.dp),
        colors = TextFieldDefaults.colors(
            focusedContainerColor = colors.surfaceContainerHigh,
            unfocusedContainerColor = colors.surfaceContainerHigh,
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent
        ),
        modifier = modifier.fillMaxWidth()
    )
}

@Composable
private fun AppRow(gui: GuiSession, app: AppEntry, revision: Int, open: (AppEntry, String, Boolean) -> Unit, pin: (AppEntry) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Box {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .clip(RoundedCornerShape(16.dp))
                .combinedClickable(role = Role.Button, onLongClickLabel = MORE, onLongClick = { menu = true }, onClick = { open(app, "", false) })
                .padding(horizontal = 8.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            AppIcon(gui, app, revision, 40.dp, RoundedCornerShape(12.dp))
            Text(app.label, fontSize = 16.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        AppMenu(app, menu, { menu = false }, open, pin)
    }
}

/** [app] as an icon over its name: a tap opens it, and a long press offers the rest. */
@Composable
fun AppTile(gui: GuiSession, app: AppEntry, open: (AppEntry, String, Boolean) -> Unit, pin: (AppEntry) -> Unit, modifier: Modifier = Modifier) {
    val revision by gui.catalog.revision.collectAsState()
    var menu by remember { mutableStateOf(false) }
    Box(modifier) {
        LauncherTile(app.label, { open(app, "", false) }, Modifier.fillMaxWidth(), onLongClick = { menu = true }) {
            AppIcon(gui, app, revision, TILE_ICON, TILE_SHAPE)
        }
        AppMenu(app, menu, { menu = false }, open, pin)
    }
}

/** Something to tap in a row of [AppTile]s, with an [icon] of [TILE_ICON]. */
@Composable
fun LauncherTile(label: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, onLongClick: (() -> Unit)? = null, icon: @Composable () -> Unit) {
    Column(
        modifier
            .clip(TILE_SHAPE)
            .combinedClickable(enabled = enabled, role = Role.Button, onLongClickLabel = MORE, onLongClick = onLongClick, onClick = onClick)
            .alpha(if (enabled) 1f else DISABLED),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        icon()
        Text(label, Modifier.padding(horizontal = 2.dp), fontSize = 12.sp, lineHeight = 16.sp, textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** [app]'s icon on a square of [side]. */
@Composable
private fun AppIcon(gui: GuiSession, app: AppEntry, revision: Int, side: Dp, shape: Shape) {
    val size = remember { gui.iconSize(large = false) }
    val icon = rememberAppIcon(gui, app, size, revision)
    Box(Modifier.size(side).background(MaterialTheme.colorScheme.surfaceContainerHigh, shape), contentAlignment = Alignment.Center) {
        val inside = Modifier.size(side * ICON_PART)
        if (icon != null) Image(icon, null, inside) else Image(painterResource(R.drawable.ic_guest_app), null, inside)
    }
}

/** How big a [LauncherTile]'s icon is. */
val TILE_ICON = 48.dp

/** What a [LauncherTile]'s icon stands on. */
val TILE_SHAPE = RoundedCornerShape(16.dp)

private const val MORE = "More"
private const val SEARCH_APPS = "Search apps"
private const val ICON_PART = 0.7f
private const val DISABLED = 0.38f
