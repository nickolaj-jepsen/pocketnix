package dev.nickolaj.pocketnix.managed

import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.Updates
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.Banner
import dev.nickolaj.pocketnix.core.BannerTone
import dev.nickolaj.pocketnix.core.EngineCapabilities
import dev.nickolaj.pocketnix.core.FeatureContent
import dev.nickolaj.pocketnix.core.FeatureDialog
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

const val CONFIGURE = "Configure"
const val MENU_CONFIGURE = "managed.configure"
const val MENU_UPDATES = "managed.updates"
const val MENU_UPDATE = "managed.update"
const val BANNER_UPDATES = "managed.updates"

// A log line it quotes may be any length.
private const val BANNER_LINES = 2

/** What the managed feature's UI draws with, which the app assembles: one needs a neighbouring feature and the VM. */
class ManagedScreens(
    /** System and updates. */
    val updates: (dismiss: () -> Unit) -> FeatureContent,
    /** The guest's configuration. */
    val configure: (dismiss: () -> Unit) -> FeatureContent,
    /** The form that sets up the disk. */
    val setup: FeatureContent
)

/**
 * The managed feature's entries in the main menu, with one of its own for an update that is
 * [updateAvailable]: none unless the app looks after this guest's [system].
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
        if (updateAvailable) add(MenuEntry(MENU_UPDATE, "Update", run = updates))
        if (managed) add(MenuEntry(MENU_CONFIGURE, CONFIGURE, enabled = agentUp, run = configure))
        add(MenuEntry(MENU_UPDATES, "System and updates", enabled = agentUp, run = updates))
    }
}

/**
 * Whether the app looks after the system of a guest whose agent is at [link]: only
 * on a disk of the phone's, as [capabilities] say. A remote's agent also advertises
 * `managed`, to answer `disabled`, and reports that machine's real generations.
 */
fun looksAfterSystem(capabilities: EngineCapabilities, link: ControlChannel.Link): Boolean = capabilities.localDisk && (link as? ControlChannel.Link.Up)?.serves(Wire.FEATURE_MANAGED) != false

/**
 * The banner for a guest the phone is working on (its first rebuild, say):
 * what it does, and the way to the details. Null for a guest not [managed], and
 * one with nothing under way.
 */
fun updatesBanner(managed: Boolean, u: Updates?, syncError: String?, retry: () -> Unit = {}, details: () -> Unit = {}): Banner? {
    if (!managed || u == null) return null
    val failed = syncError?.takeIf { !u.busy && u.blocked == null }
    if (!u.busy && u.blocked == null && failed == null) return null
    val text = when {
        u.busy -> "${updateStatus(u)} ${u.log.lastOrNull().orEmpty()}"
        failed != null -> "Your settings aren't applied yet: $failed"
        else -> "An update waits for your yes to compile on the phone."
    }
    val tone = when {
        failed != null -> BannerTone.ERROR
        u.blocked != null -> BannerTone.ACCENT
        else -> BannerTone.NEUTRAL
    }
    return Banner(BANNER_UPDATES, text, listOfNotNull(failed?.let { UiAction("Retry", retry) }, UiAction("Details", details)), BANNER_LINES, tone = tone)
}

/**
 * The managed feature's part of the main screen. A setup happens with the
 * guest off and an update's state outlives the link, so nothing here ends with
 * a detach: it follows the channel's state and what the engine still needs.
 */
class ManagedUi(
    feature: ManagedFeature,
    control: ControlChannel,
    scope: CoroutineScope,
    /** What the active engine still needs from the phone. */
    unmet: StateFlow<List<Requirement>>,
    /** The [Requirement.id] of a disk, which [ManagedScreens.setup] makes. */
    diskRequirement: String,
    /** The active engine's. */
    capabilities: StateFlow<EngineCapabilities>,
    private val screens: ManagedScreens
) : NoFeatureUi() {
    private val open = OpenDialogs()

    private fun openUpdates() = open.show("managed.updates", screens.updates)

    override val banners: StateFlow<List<Banner>> = combine(control.config, control.updates, feature.syncError, capabilities) { cfg, u, err, engine ->
        listOfNotNull(updatesBanner(engine.localDisk && cfg?.managedFlake != null, u, err, feature::retrySync, ::openUpdates))
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    override val menuEntries: StateFlow<List<MenuEntry>> = combine(control.config, control.link, control.updates, capabilities) { cfg, link, u, engine ->
        managedMenuEntries(
            managed = cfg?.managedFlake != null,
            agentUp = link is ControlChannel.Link.Up,
            updateAvailable = u?.available != null,
            system = looksAfterSystem(engine, link),
            configure = { open.show("managed.configure", screens.configure) },
            updates = ::openUpdates
        )
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    override val dialogs: StateFlow<List<FeatureDialog>> get() = open.list

    // No text of its own: the form says it all.
    override val requirements: StateFlow<List<RequirementPrompt>> = unmet
        .map { missing -> missing.filter { it.id == diskRequirement }.map { RequirementPrompt(it, "", null, screens.setup) } }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())
}

/** The line that says what an update's doing. */
fun updateStatus(u: Updates): String = when {
    u.state == "checking" -> "Checking for an update…"
    u.state == "fetching" -> "Downloading ${u.available?.let(::storeName) ?: "the update"}…"
    u.state == "switching" -> "Switching…"
    u.state == "installing" -> "Installing packages…"
    u.state == "cleaning" -> "Freeing space…"
    u.sources.isEmpty() -> "No update source is configured (pocketnix.guest.updates)."
    u.available != null -> "Update available from ${sourceName(u.source)}: ${storeName(u.available.orEmpty())}"
    u.checkedAt > 0 -> "Up to date (checked ${DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(u.checkedAt * 1000))})."
    else -> "Not checked yet."
}

private fun sourceName(s: String?) = when (s) {
    "buildHost" -> "the build host"
    "published" -> "the published path"
    "local" -> "this guest's flake"
    else -> s ?: "?"
}

/** /nix/store/<hash>-nixos-system-host-26.05… → nixos-system-host-26.05… */
private fun storeName(path: String) = path.substringAfterLast('/').substringAfter('-')
