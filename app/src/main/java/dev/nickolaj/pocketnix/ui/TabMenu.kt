package dev.nickolaj.pocketnix.ui

import android.content.Context
import dev.nickolaj.pocketnix.Vm
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.core.requireFeature
import dev.nickolaj.pocketnix.coreui.MenuAction
import dev.nickolaj.pocketnix.gui.GuiFeature
import dev.nickolaj.pocketnix.terminal.Tab
import dev.nickolaj.pocketnix.terminal.TerminalFeature

const val RENAME = "Rename…"
const val NEW_TAB = "New tab"
const val REOPEN = "Reopen"

/**
 * A terminal tab's long-press menu: the console gets only Share transcript,
 * an [ended] tab also Reopen. Every action runs inside [guard]: a throw on
 * the main thread would kill the app and the VM.
 */
fun tabMenu(
    console: Boolean,
    ended: Boolean,
    canOpen: Boolean,
    rename: () -> Unit,
    newTab: () -> Unit,
    shareTranscript: () -> Unit,
    reopen: () -> Unit
): List<MenuAction> = buildList {
    if (ended) add(MenuAction(REOPEN, enabled = canOpen) { guard("reopening the tab") { reopen() } })
    if (!console) {
        add(MenuAction(RENAME) { guard("renaming the tab") { rename() } })
        add(MenuAction(NEW_TAB, enabled = canOpen) { guard("opening a tab") { newTab() } })
    }
    add(MenuAction(SHARE_TRANSCRIPT) { guard("sharing the transcript") { shareTranscript() } })
}

/**
 * [tab]'s long-press menu on [vm]; [rename] asks for the new title. Empty
 * when building it fails: it's built during composition, where a throw would
 * kill the app and the VM.
 */
fun chipMenu(vm: Vm, tab: Tab, rename: () -> Unit): List<MenuAction> = guard("building the tab menu", emptyList()) {
    val terminal = vm.features.requireFeature<TerminalFeature>()
    tabMenu(
        console = tab.kind == Tab.Kind.Console,
        ended = tab.ended,
        canOpen = vm.control.link.value is ControlChannel.Link.Up,
        rename = rename,
        newTab = { (tab.kind as? Tab.Kind.Pty)?.let { terminal.openTab(it.profile) } },
        shareTranscript = { vm.terminalActions.shareTranscript(tab) },
        reopen = { terminal.reopenTab(tab.id)?.let { terminal.tabs.select(it.id) } }
    )
}

/** Starts every ended terminal tab again, each in its place. */
fun TerminalFeature.reopenEndedTabs() {
    for (tab in tabs.all().filter { it.ended }) reopenTab(tab.id)
}

/** An entry of the ⋮ menu; [mainMenu] picks which show. */
enum class MainItem(val label: String) {
    APPS("Apps"),
    MOVE_OUT(dev.nickolaj.pocketnix.gui.MOVE_OUT),
    REOPEN_ENDED("Reopen ended tabs"),
    COMMANDS("Commands"),
    CONFIGURE("Configure"),
    UPDATES("System and updates"),
    SETTINGS("Settings"),
    KEEP_SCREEN_ON("Keep screen on"),
    REBOOT("Reboot"),
    RESTART_BOOT_MENU("Restart with boot menu"),
    START_BOOT_MENU("Start with boot menu")
}

/** What the ⋮ menu's entries depend on. */
data class MainMenuState(
    val apps: Boolean,
    val windowShown: Boolean,
    val agentUp: Boolean,
    val endedTabs: Boolean,
    val keepScreenOn: Boolean,
    val running: Boolean,
    /** The engine reaches a boot menu ([dev.nickolaj.pocketnix.core.EngineCapabilities.bootMenu]). */
    val bootMenu: Boolean,
    val canStart: Boolean,
    /** The guest is managed: the app configures it. */
    val managed: Boolean = false
)

/**
 * Whether the ⋮ menu offers the launcher: for a guest with GUI on
 * ([guiEnabled]), apps listed from before ([listed]), or a [managed] guest,
 * whose launcher runs nixpkgs packages in a tab without a GUI.
 */
internal fun showsApps(guiEnabled: Boolean?, listed: Boolean, managed: Boolean): Boolean = guiEnabled == true || listed || managed

/** [vm]'s ⋮ menu state now, with window [shownWindow] on screen (0: the terminal). */
fun mainMenuState(context: Context, vm: Vm, shownWindow: Int) = MainMenuState(
    apps = showsApps(vm.control.config.value?.gui?.enable, vm.features.requireFeature<GuiFeature>().session.catalog.apps.isNotEmpty(), vm.control.config.value?.managedFlake != null),
    windowShown = shownWindow != 0,
    agentUp = vm.control.link.value is ControlChannel.Link.Up,
    endedTabs = vm.features.requireFeature<TerminalFeature>().tabs.all().any { it.ended },
    keepScreenOn = vm.settings.keepScreenOn,
    running = vm.state.value == VmState.Running || vm.state.value == VmState.Starting,
    bootMenu = vm.engine.value.capabilities.bootMenu,
    canStart = missingRequirements(context, vm).isEmpty(),
    managed = vm.control.config.value?.managedFlake != null
)

/** The ⋮ menu for [s]; choosing an entry calls [run] with it, inside [guard]. */
fun mainMenu(s: MainMenuState, run: (MainItem) -> Unit): List<MenuAction> = buildList {
    fun item(i: MainItem, enabled: Boolean = true, label: String = i.label) = add(MenuAction(label, enabled) { guard("menu: ${i.label}") { run(i) } })
    if (s.apps) item(MainItem.APPS)
    if (s.windowShown) item(MainItem.MOVE_OUT)
    item(MainItem.REOPEN_ENDED, enabled = s.endedTabs && s.agentUp)
    item(MainItem.COMMANDS, enabled = s.agentUp)
    if (s.managed) item(MainItem.CONFIGURE, enabled = s.agentUp)
    item(MainItem.UPDATES, enabled = s.agentUp)
    item(MainItem.SETTINGS)
    item(MainItem.KEEP_SCREEN_ON, label = if (s.keepScreenOn) "✓ ${MainItem.KEEP_SCREEN_ON.label}" else MainItem.KEEP_SCREEN_ON.label)
    if (s.running) {
        item(MainItem.REBOOT, enabled = s.agentUp)
        if (s.bootMenu) item(MainItem.RESTART_BOOT_MENU)
    } else if (s.bootMenu) {
        item(MainItem.START_BOOT_MENU, enabled = s.canStart)
    }
}
