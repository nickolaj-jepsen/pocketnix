package dev.nickolaj.pocketnix.managed

import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.Updates
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.Banner
import dev.nickolaj.pocketnix.core.BannerTone
import dev.nickolaj.pocketnix.core.EngineCapabilities
import dev.nickolaj.pocketnix.core.FeatureContent
import dev.nickolaj.pocketnix.core.FeatureDialog
import dev.nickolaj.pocketnix.core.FeatureSheet
import dev.nickolaj.pocketnix.core.MenuEntry
import dev.nickolaj.pocketnix.core.NoFeatureUi
import dev.nickolaj.pocketnix.core.OpenDialogs
import dev.nickolaj.pocketnix.core.Requirement
import dev.nickolaj.pocketnix.core.RequirementPrompt
import dev.nickolaj.pocketnix.core.UiAction
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

const val MENU_CONFIGURE = "managed.configure"
const val MENU_UPDATES = "managed.updates"
const val BANNER_UPDATES = "managed.updates"

/** The name of [MENU_CONFIGURE]'s entry and of its sheet. */
const val CONFIGURE = "Packages and services"

/** The name of [MENU_UPDATES]' entry and of its sheet. */
const val SYSTEM = "System and updates"

// A log line may be any length, and the next one's banner is to stand as high.
private const val LOG_LINES = 2

// An agent's error may be any length too. More than the app's LINES_BESIDE, or a long one is cut off beside the buttons.
private const val BANNER_LINES = 4

/** What the managed feature's UI draws with, which the app assembles: they need a neighbouring feature and the VM. */
class ManagedScreens(
    /** The [SYSTEM] sheet. */
    val updates: FeatureSheet,
    /** The [CONFIGURE] sheet. */
    val configure: FeatureSheet,
    /** The form that sets up the disk. */
    val setup: FeatureContent
)

/**
 * The managed feature's entries in the main menu: none unless the app looks after this guest's [system], and only
 * [SYSTEM] for one that isn't [managed]. They're there, but off, while no agent is up.
 */
fun managedMenuEntries(
    managed: Boolean,
    agentUp: Boolean,
    updateAvailable: Boolean,
    system: Boolean = true,
    configure: () -> Unit = {},
    updates: () -> Unit = {}
): List<MenuEntry> = if (!system) {
    emptyList()
} else {
    buildList {
        if (managed) add(MenuEntry(MENU_CONFIGURE, CONFIGURE, enabled = agentUp, run = configure))
        add(MenuEntry(MENU_UPDATES, if (updateAvailable) "$SYSTEM (update ready)" else SYSTEM, enabled = agentUp, run = updates))
    }
}

/**
 * Whether the app looks after the system of a guest whose agent is at [link]: only
 * on a disk of the phone's, as [capabilities] say. A remote's agent also advertises
 * `managed`, to answer `disabled`, and reports that machine's real generations.
 */
fun looksAfterSystem(capabilities: EngineCapabilities, link: ControlChannel.Link): Boolean = capabilities.localDisk && (link as? ControlChannel.Link.Up)?.serves(Wire.FEATURE_MANAGED) != false

/**
 * The banner for a [managed] guest: the [question] it waits on, else what the phone is [working] on in it (its first
 * rebuild, say), else the first of [failures]. Null without any, and for a guest that isn't managed. [details] opens
 * [SYSTEM], and [open] [CONFIGURE].
 */
fun updatesBanner(
    managed: Boolean,
    u: Updates?,
    working: Work? = null,
    question: Work? = null,
    failures: Map<Work, Failure> = emptyMap(),
    retry: () -> Unit = {},
    details: () -> Unit = {},
    open: () -> Unit = {}
): Banner? {
    if (!managed || u == null) return null
    fun banner(text: String, tone: BannerTone, vararg actions: UiAction?, lines: Int = BANNER_LINES) = Banner(BANNER_UPDATES, text, listOfNotNull(*actions), lines, tone = tone)
    fun sheet(work: Work) = when (work) {
        Work.CHOICES, Work.PACKAGES -> UiAction("Open", open)
        Work.UPDATE, Work.SWITCH -> UiAction("Details", details)
    }
    if (question != null) return banner(waitsForYes(question), BannerTone.ACCENT, sheet(question))
    if (u.busy) return banner("${updateStatus(u, working)} ${withoutStorePaths(u.log.lastOrNull().orEmpty())}", BannerTone.NEUTRAL, UiAction("Details", details), lines = LOG_LINES)
    val (work, failure) = failures.entries.minByOrNull { it.key } ?: return null
    if (failure.blocked != null) return banner(waitsForYes(work), BannerTone.ACCENT, sheet(work))
    return banner(notDone(work, failure.why), BannerTone.ERROR, UiAction("Try again", retry).takeIf { work == Work.CHOICES }, sheet(work))
}

private fun waitsForYes(work: Work) = when (work) {
    Work.CHOICES -> "$CONFIGURE wait"
    Work.PACKAGES -> "A package waits"
    Work.UPDATE, Work.SWITCH -> "An update waits"
} + " for your yes to compile on the phone."

/** What someone reads of [work] that failed for [why]. */
internal fun notDone(work: Work, why: String) = when (work) {
    Work.CHOICES -> "$CONFIGURE aren't applied yet"
    Work.UPDATE -> "The update failed"
    Work.SWITCH -> "Switching to another generation failed"
    Work.PACKAGES -> "Changing the packages failed"
} + ": $why"

/**
 * The managed feature's part of the main screen. A setup happens with the
 * guest off and an update's state outlives the link, so nothing here ends with
 * a detach: it follows the channel's state and what the engine still needs.
 */
class ManagedUi(
    private val feature: ManagedFeature,
    control: ControlChannel,
    scope: CoroutineScope,
    /** What the active engine still needs from the phone. */
    unmet: StateFlow<List<Requirement>>,
    /** The [Requirement.id] of a disk, which [ManagedScreens.setup] makes. */
    diskRequirement: String,
    /** The active engine's. */
    capabilities: StateFlow<EngineCapabilities>,
    screens: ManagedScreens
) : NoFeatureUi() {
    private val open = OpenDialogs()

    /** This guest's [SYSTEM] sheet. It tells of its own failures, which are read when it goes. */
    val updates: FeatureSheet = readsOnLeaving(screens.updates, Work.UPDATE, Work.SWITCH)

    /** This guest's [CONFIGURE] sheet; see [updates]. */
    val configure: FeatureSheet = readsOnLeaving(screens.configure, Work.PACKAGES)

    private fun readsOnLeaving(sheet: FeatureSheet, vararg works: Work): FeatureSheet = { back, dismiss ->
        fun reading(leave: () -> Unit) = {
            feature.read(*works)
            leave()
        }
        sheet(back?.let(::reading), reading(dismiss))
    }

    private fun openUpdates() = open.show("managed.updates") { updates(null, it) }

    private fun openConfigure() = open.show("managed.configure") { configure(null, it) }

    private val managed = combine(control.config, capabilities) { cfg, engine -> engine.localDisk && cfg?.managedFlake != null }

    override val banners: StateFlow<List<Banner>> = combine(managed, control.updates, feature.working, feature.question, feature.failures) { managed, u, working, question, failures ->
        listOfNotNull(updatesBanner(managed, u, working, question?.work, failures, feature::retrySync, ::openUpdates, ::openConfigure))
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    override val menuEntries: StateFlow<List<MenuEntry>> = combine(control.config, control.link, control.updates, capabilities, feature.choices) { cfg, link, u, engine, choices ->
        managedMenuEntries(
            // Before the agent sends a config, the app's own selections say so.
            managed = cfg?.managedFlake != null || (cfg == null && choices.selections != null),
            agentUp = link is ControlChannel.Link.Up,
            updateAvailable = u?.available != null,
            system = looksAfterSystem(engine, link),
            configure = ::openConfigure,
            updates = ::openUpdates
        )
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    override val dialogs: StateFlow<List<FeatureDialog>> get() = open.list

    // No text of its own: the form says it all.
    override val requirements: StateFlow<List<RequirementPrompt>> = unmet
        .map { missing -> missing.filter { it.id == diskRequirement }.map { RequirementPrompt(it, "", null, screens.setup) } }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())
}

/** The line that says what the guest's system is at, with what the agent is [working] on for someone here. */
fun updateStatus(u: Updates, working: Work? = null): String {
    val choices = working == Work.CHOICES
    return when {
        u.state == "checking" -> if (choices) "Applying your changes…" else "Checking for an update…"
        u.state == "fetching" -> if (choices) "Applying your changes: downloading…" else "Downloading the update…"
        u.state == "switching" -> if (choices) "Applying your changes: switching…" else "Switching…"
        u.state == "installing" -> "Working on packages…"
        u.state == "cleaning" -> "Freeing space…"
        u.sources.isEmpty() -> "This VM is updated from a computer, or with nixos-rebuild in a terminal."
        u.available != null -> "A new system is ready."
        u.checkedAt > 0 -> "Up to date (checked ${DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(u.checkedAt * 1000))})."
        else -> "Not checked yet."
    }
}

/** What [updateStatus] speaks of, by its name in the store and where it's from; null for nothing. */
internal fun updateName(u: Updates): String? = u.available?.let { path -> listOfNotNull(withoutStorePaths(path), sourceName(u.source)).joinToString(" from ") }

private fun sourceName(s: String?) = when (s) {
    "buildHost" -> "the build host"
    "published" -> "the published path"
    "local" -> "this VM's flake"
    else -> s
}

private val STORE_PATH = Regex("/nix/store/[0-9a-z]{32}-")

/** [text] with /nix/store/<hash>-nixos-system-host-26.05… as nixos-system-host-26.05… */
internal fun withoutStorePaths(text: String) = text.replace(STORE_PATH, "")
