package dev.nickolaj.pocketnix.terminal

import android.content.Context
import android.view.View
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.core.FeatureContent
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.ComposeContent
import dev.nickolaj.pocketnix.coreui.Modifiers
import dev.nickolaj.pocketnix.coreui.PageKeys
import dev.nickolaj.pocketnix.coreui.ShellPage
import java.lang.ref.WeakReference
import kotlinx.coroutines.CoroutineScope

/** The terminal's composables: a page per tab in the shell's strip, and what goes with them. */
internal class TerminalPages(
    private val terminal: TerminalFeature,
    private val ui: TerminalUi,
    private val control: ControlChannel,
    private val settings: TerminalSettings,
    private val actions: TerminalActions,
    /** The app's, which the pages' own scopes come from. */
    private val scope: CoroutineScope,
    private val density: (Context) -> Float,
    /** Runs something on the main thread later, for a view. */
    private val post: (View, () -> Unit) -> Unit = { view, run -> view.post(run) }
) {
    // What the palette acts on: that of the page that had the focus last, until it's released.
    private var controller by mutableStateOf<TerminalController?>(null)

    private val pages = LinkedHashSet<TerminalPage>()
    private var focusedPage: TerminalPage? = null

    // Whose pages share the modifiers.
    private var pagesContext = WeakReference<Context>(null)

    // Outlive the pages, which go and come back with the strip's position.
    private val drafts = HashMap<Int, Draft>()

    /** Those of sessions no tab shows now, as another guest is active: a tab that shows one again has another id. By guest and [TabSession.agentId]. */
    private val awayDrafts = HashMap<Pair<String, String>, Draft>()

    /** What the person has written in a terminal's composer and not sent. */
    class Draft(var session: TabSession?) {
        val text = mutableStateOf("")
        val place = ComposerPlace()
    }

    /** The extra keys' modifiers, one state for every terminal on the screen; a new screen starts with none on. */
    var modifiers = Modifiers()
        private set

    /** The command palette. */
    fun palette(dismiss: () -> Unit): FeatureContent = ComposeContent {
        val c = controller
        if (c != null) PaletteDialog(terminal, control, c, dismiss) else LaunchedEffect(Unit) { dismiss() }
    }

    /** Asks for [tab]'s new title. */
    fun rename(tab: Tab, dismiss: () -> Unit): FeatureContent {
        val shown = tab.title
        return ComposeContent { RenameDialog(shown, onDismiss = dismiss) { terminal.tabs.rename(tab.id, it, shown) } }
    }

    /** Tab [tab]'s page in the shell's strip. The pages of one activity have to be opened with the same context. */
    fun page(tab: Int): ShellPage = ShellPage { context, host ->
        if (pagesContext.get() !== context) {
            modifiers = Modifiers()
            pagesContext = WeakReference(context)
        }
        TerminalPage(context, host, tab, terminal, this, settings, actions, scope, density(context), post).also { pages += it }
    }

    /** Whether the page the person works in has its composer on the screen. */
    val composerShows: Boolean get() = focusedPage?.draft?.place?.show != null

    /** Opens the keyboard on the page the person works in, for its composer. */
    fun compose() {
        val page = focusedPage ?: return
        page.draft.place.typing = true
        page.controller.showKeyboard()
    }

    /** Tab [tab]'s, as long as it's open. */
    fun draft(tab: Int): Draft = drafts.getOrPut(tab) { Draft(sessionOf(tab)) }

    private fun sessionOf(tab: Int) = terminal.tabs.all().firstOrNull { it.id == tab }?.session

    /** The tabs are now [tabs]: the drafts of closed ones are forgotten, and those of a session that comes back are its new tab's. */
    fun keepDrafts(tabs: List<Tab>) {
        val sessions = tabs.associate { it.id to it.session }
        for ((id, draft) in drafts.toMap()) {
            if (id in sessions) {
                draft.session = sessions[id]
                continue
            }
            drafts -= id
            val s = draft.session ?: continue
            if (draft.text.value.isNotEmpty() && !s.closedForGood && s.agentId.isNotEmpty()) awayDrafts[s.guest to s.agentId] = draft
        }
        if (awayDrafts.isEmpty()) return
        for (tab in tabs) awayDrafts.remove(tab.host to tab.agentId)?.let { drafts[tab.id] = it.apply { session = tab.session } }
    }

    /** Whether tab [tab]'s page is the one the person works in. */
    fun isFocused(tab: Int): Boolean = focusedPage?.tab == tab

    /** Waits for a menu over tab [tab]'s page to be gone, if that's the one the person works in. */
    suspend fun awaitWindow(tab: Int) {
        focusedPage?.takeIf { it.tab == tab }?.controller?.awaitWindow()
    }

    fun pageFocused(page: TerminalPage) {
        focusedPage = page
        controller = page.controller
    }

    fun pageUnfocused(page: TerminalPage) {
        if (focusedPage === page) focusedPage = null
    }

    fun pageReleased(page: TerminalPage) {
        pageUnfocused(page)
        if (controller === page.controller) controller = null
        pages -= page
        if (pages.isEmpty()) ui.closeComposer()
    }

    /** [TerminalUi.reopen]. */
    fun reopen(tab: Int) = ui.reopen(tab)

    /** Below the text of tab [tab], which is over: what ended it, and what to do about it. */
    @Composable
    fun EndedRow(tab: Int, by: String) {
        val link by control.link.collectAsState()
        val colors = MaterialTheme.colorScheme
        Surface(Modifier.fillMaxSize(), color = colors.surfaceContainerHigh) {
            Row(Modifier.padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(by, Modifier.weight(1f), color = colors.onSurfaceVariant, fontSize = 15.sp, lineHeight = 17.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                TextButton({ guard("starting the terminal again") { terminal.reopenTab(tab)?.let { terminal.tabs.select(it.id) } } }, enabled = link is ControlChannel.Link.Up) { Text(Again.NEW.label) }
                TextButton({ guard("closing the ended terminal") { terminal.tabs.close(tab) } }) { Text("Close") }
            }
        }
    }

    /** What the bar's keys type into [c]. */
    fun keys(c: TerminalController) = PageKeys(c.modifiers, control.config, c::press)

    /** The composer for [c] with [draft], while it's open. */
    @Composable
    fun Footer(c: TerminalController, draft: Draft) {
        val open by ui.composerOpen.collectAsState()
        if (open) Composer(c, draft.text, draft.place, ui::closeComposer)
    }
}

/** Asks for a terminal's new title in place of [current]; an empty one clears the user's. */
@Composable
private fun RenameDialog(current: String, onDismiss: () -> Unit, onRename: (String) -> Unit) {
    var title by remember { mutableStateOf(TextFieldValue(current, TextRange(0, current.length))) }
    val focus = remember { FocusRequester() }
    val rename = {
        onDismiss()
        guard("renaming the terminal") { onRename(title.text) }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Rename terminal") },
        text = {
            OutlinedTextField(
                title,
                { title = it },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { rename() }),
                modifier = Modifier.fillMaxWidth().focusRequester(focus)
            )
            LaunchedEffect(Unit) { focus.requestFocus() }
        },
        confirmButton = { TextButton(onClick = rename) { Text("Rename") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
