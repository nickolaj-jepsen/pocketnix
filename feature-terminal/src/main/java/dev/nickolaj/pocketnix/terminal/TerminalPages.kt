package dev.nickolaj.pocketnix.terminal

import android.content.Context
import android.view.View
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.core.FeatureContent
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.ComposeContent
import dev.nickolaj.pocketnix.coreui.ExtraKeysBar
import dev.nickolaj.pocketnix.coreui.Modifiers
import dev.nickolaj.pocketnix.coreui.ShellPage
import dev.nickolaj.pocketnix.coreui.extraKeyRows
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

    /** Bumped when [modifiers] change, for the extra keys to redraw. */
    var modifierRevision by mutableIntStateOf(0)
        private set

    /** The command palette. */
    fun palette(dismiss: () -> Unit): FeatureContent = ComposeContent {
        val c = controller
        if (c != null) PaletteDialog(terminal, control, c, dismiss) else LaunchedEffect(Unit) { dismiss() }
    }

    /** Asks for [tab]'s new title. */
    fun rename(tab: Tab, dismiss: () -> Unit): FeatureContent = ComposeContent {
        RenameDialog(tab.title, onDismiss = dismiss) { terminal.tabs.rename(tab.id, it) }
    }

    /** Tab [tab]'s page in the shell's strip. The pages of one activity have to be opened with the same context. */
    fun page(tab: Int): ShellPage = ShellPage { context, host ->
        if (pagesContext.get() !== context) {
            modifiers = Modifiers()
            modifiersChanged()
            pagesContext = WeakReference(context)
        }
        TerminalPage(context, host, tab, terminal, this, settings, actions, scope, density(context), post).also { pages += it }
    }

    /** Opens the keyboard for the page the person works in. */
    fun showKeyboard() {
        focusedPage?.controller?.showKeyboard()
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

    /** The text size was changed in [from], which the other live pages follow. */
    fun textSizeChanged(from: TerminalPage, px: Int) {
        for (p in pages) if (p !== from) guard("the text size") { p.controller.setTextSize(px) }
    }

    fun modifiersChanged() {
        modifierRevision++
    }

    /** [TerminalUi.reopen]. */
    fun reopen(tab: Int) = ui.reopen(tab)

    fun shareTranscript(tab: Tab) = actions.shareTranscript(tab)

    /** The extra keys for [c], and the composer with [draft] while it's open. */
    @Composable
    fun Keys(c: TerminalController, draft: Draft) {
        val config by control.config.collectAsState()
        val composerOpen by ui.composerOpen.collectAsState()
        ExtraKeysBar(
            rows = extraKeyRows(config),
            modifiers = c.modifiers,
            revision = modifierRevision,
            onKey = c::press,
            onKeyboard = c::toggleKeyboard,
            onCompose = ui::toggleComposer
        )
        if (composerOpen) Composer(c, draft.text, draft.place)
    }
}

/** Asks for a tab's new title, starting from [current]; an empty one clears the user's. */
@Composable
private fun RenameDialog(current: String, onDismiss: () -> Unit, onRename: (String) -> Unit) {
    var title by remember { mutableStateOf(current) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Rename tab") },
        text = { OutlinedTextField(title, { title = it }, singleLine = true, modifier = Modifier.fillMaxWidth()) },
        confirmButton = {
            TextButton(onClick = {
                onDismiss()
                guard("renaming the tab") { onRename(title) }
            }) { Text("Rename") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
