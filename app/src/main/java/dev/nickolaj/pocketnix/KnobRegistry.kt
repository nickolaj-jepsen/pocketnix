package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.core.EngineCapabilities
import dev.nickolaj.pocketnix.core.Feature
import dev.nickolaj.pocketnix.core.Knob
import dev.nickolaj.pocketnix.core.KnobScope
import dev.nickolaj.pocketnix.core.KnobType
import dev.nickolaj.pocketnix.core.KnobValues
import dev.nickolaj.pocketnix.core.Visibility
import dev.nickolaj.pocketnix.core.VisibilityContext
import dev.nickolaj.pocketnix.engine.ALL_CORES_SETTING
import dev.nickolaj.pocketnix.gui.GuiBackends
import dev.nickolaj.pocketnix.terminal.TERMINAL_ENGINES
import dev.nickolaj.pocketnix.terminal.TextSize
import dev.nickolaj.pocketnix.terminal.ghostty.GhosttyEngine
import dev.nickolaj.pocketnix.terminal.termux.TermuxEngine

/**
 * The app's knobs, each declared once: [Settings] stores them under their ids,
 * [rows] are those of the settings and of a host's page, and `ControlActivity` reads their extras
 * through [applyExtras]. Ids and extra names are wire names (the CLI's
 * `provision` sends some), so neither changes. A knob a feature uses is on its
 * [Feature.knobs], which is how it gets into [all].
 */
object KnobRegistry {
    val memoryMb = Knob("memoryMb", KnobType.INT, 2048, Visibility.Always, KnobScope.BEFORE_BOOT, perGuest = true, range = 512..65_536)

    /** 1, or 0 for one vCPU per host core; an extra other than 1 means 0. */
    val cpus = Knob(
        "cpus",
        KnobType.INT,
        0,
        Visibility.Always,
        KnobScope.BEFORE_BOOT,
        perGuest = true,
        parse = { raw -> (raw as? Int)?.let { if (it == 1) 1 else 0 } },
        range = 0..1
    )

    /** Only one networked VM can run on a device at a time. */
    val network = Knob("network", KnobType.BOOL, true, Visibility.Always, KnobScope.BEFORE_BOOT, perGuest = true)

    /** A speaker for the guest. */
    val audio = Knob("audio", KnobType.BOOL, false, Visibility.DebugOnly, KnobScope.BEFORE_BOOT, perGuest = true)

    /** Guest RAM in the app's memory, so GUI frames cross without a copy over the stream; off only for A/B tests, so a release build reads the default. */
    val guestRam = Knob("guestRam", KnobType.BOOL, true, Visibility.DebugOnly, KnobScope.BEFORE_BOOT, perGuest = true)

    /** Where the release's base image and package index are, instead of GitHub; "" for GitHub. */
    val releaseUrl = Knob(
        "releaseUrl",
        KnobType.STRING,
        "",
        Visibility.DebugOnly,
        KnobScope.LIVE,
        perGuest = false,
        action = ControlActivity.ACTION_SETUP
    )

    /** The compositor sends content hashes, and the app checks every commit against them; read at each GUI start. */
    val guiHashes = Knob("guiHashes", KnobType.BOOL, false, Visibility.DebugOnly, KnobScope.LIVE, perGuest = false)

    /**
     * Which GUI backend shows a guest that advertises both; [GuiBackends.choose] goes by it. With no features seen it takes a value
     * and reads as stored, for a stopped VM and for the backend's start, which can come before the features are noted; its row waits for them.
     */
    val guiBackend = Knob(
        "gui.backend",
        KnobType.ENUM,
        GuiBackends.WAYLAND,
        Visibility.When { it.features == null || GuiBackends.offersChoice(it.features) },
        KnobScope.LIVE,
        perGuest = true,
        values = GuiBackends.IDS
    )

    /**
     * Busy windows may cross as H.264 (gui-protocol.md, Video commits), decoded per window. Debug builds alone: guest
     * output reaches a hardware decoder, and taking it out of debug is the owner's call. Read at the GUI link's dial.
     */
    val guiVideoEncoding = Knob("gui.videoEncoding", KnobType.BOOL, false, Visibility.DebugOnly, KnobScope.LIVE, perGuest = false)

    val startOnBoot = Knob("startOnBoot", KnobType.BOOL, false, Visibility.Always, KnobScope.LIVE, perGuest = false, extra = null)

    /** Off by default: the screen is the phone's biggest battery draw. */
    val keepScreenOn = Knob("keepScreenOn", KnobType.BOOL, false, Visibility.Always, KnobScope.LIVE, perGuest = false, extra = null)

    /** The terminals' text size, as [TextSize] has it. */
    val textSize = Knob("textSize", KnobType.INT, 0, Visibility.Always, KnobScope.LIVE, perGuest = false, extra = null)

    /** The guest's sleep inhibitors may hold a wake lock; off overrides the module. */
    val wakeLocks = Knob("wakeLocks", KnobType.BOOL, true, Visibility.Always, KnobScope.LIVE, perGuest = true, extra = null)

    /** Debug builds: behave as on a phone without AVF, for what a local guest asks and runs on. The local record keeps its engine. */
    val forceNoAvf = Knob("forceNoAvf", KnobType.BOOL, false, Visibility.DebugOnly, KnobScope.BEFORE_BOOT, perGuest = false)

    /**
     * The local VM runs in a process of its own, which outlives the app's. A VM that runs already stays where it is, whatever this says.
     */
    val vmProcess = Knob("vmProcess", KnobType.BOOL, false, Visibility.DebugOnly, KnobScope.BEFORE_BOOT, perGuest = false)

    /** What runs a new terminal tab: ghostty, or Termux, the way back and the fallback where the ghostty library is missing. */
    val terminalEngine = Knob(
        "terminal.engine",
        KnobType.ENUM,
        GhosttyEngine.id,
        Visibility.Always,
        KnobScope.LIVE,
        perGuest = false,
        values = TERMINAL_ENGINES.map { it.id }
    )

    /** With navigation buttons, a swipe from a side of the screen moves the strip; off leaves both sides to the page. With gesture navigation they're Android's Back, whatever this says. */
    val shellEdges = Knob("shell.edges", KnobType.BOOL, true, Visibility.Always, KnobScope.LIVE, perGuest = false)

    // The knobs that are the app's own, not a feature's.
    private val own: List<Knob<*>> = listOf(memoryMb, cpus, network, guestRam, forceNoAvf, vmProcess, startOnBoot, wakeLocks, shellEdges)

    /**
     * Every knob of a build with [features], and [more] of the app's that it
     * makes at run time: what `ControlActivity` and the `knobs` control method
     * go by.
     *
     * @throws IllegalStateException when two share an id, which is their preference key
     */
    fun all(features: List<Feature>, more: List<Knob<*>> = emptyList()): List<Knob<*>> {
        val all = own + more + features.flatMap { it.knobs }
        check(all.map { it.id }.toSet().size == all.size) { "two knobs share a preference key" }
        return all
    }

    /** The rows of the settings and of a host's page, in their [SettingsSection]'s order. */
    val rows: List<KnobRow<*>> = listOf(
        KnobRow(textSize, "Text size", section = SettingsSection.TERMINAL),
        KnobRow(keepScreenOn, "Keep the screen on in terminals", section = SettingsSection.TERMINAL),
        KnobRow(shellEdges, "Swipe from the sides to change page", useful = { !it.backGesture }),
        KnobRow(memoryMb, "Memory", localOnly = true),
        KnobRow(startOnBoot, "Start the VM when the phone boots", localOnly = true, section = SettingsSection.HOST),
        KnobRow(wakeLocks, "Let the VM keep the phone awake", localOnly = true, detail = "Its scheduled jobs need this too"),
        KnobRow(
            guiBackend,
            "Show desktop apps as",
            choiceLabels = mapOf(GuiBackends.WAYLAND to "Separate pages", GuiBackends.VIDEO to "One desktop"),
            useful = { GuiBackends.offersChoice(it.features) }
        ),
        KnobRow(cpus, ALL_CORES_SETTING, toggle = 0 to 1, localOnly = true, useful = { it.allCores }),
        KnobRow(network, "Network", localOnly = true),
        KnobRow(
            terminalEngine,
            "Engine for new terminals",
            section = SettingsSection.ADVANCED,
            choiceLabels = mapOf(GhosttyEngine.id to "Ghostty", TermuxEngine.id to "Termux")
        ),
        KnobRow(releaseUrl, "Release files URL", section = SettingsSection.DEVELOPER),
        KnobRow(forceNoAvf, "Act as a phone without AVF", section = SettingsSection.DEVELOPER),
        KnobRow(vmProcess, "Run the VM in its own process", localOnly = true, section = SettingsSection.DEVELOPER)
    )

    /**
     * Stores [knobs]' values from an intent's extras: those of the knobs
     * that come with [action] (null for START) and are [visible]. [extra]
     * returns an extra's raw value, null when it's absent; an absent or
     * unaccepted ([accept]) extra leaves its knob as it was.
     */
    fun applyExtras(knobs: List<Knob<*>>, values: KnobValues, visible: (Knob<*>) -> Boolean, action: String?, extra: (String) -> Any?) {
        for (knob in knobs) {
            if (knob.action == action && visible(knob)) apply(values, knob, extra)
        }
    }

    private fun <T : Any> apply(values: KnobValues, knob: Knob<T>, extra: (String) -> Any?) {
        val raw = extra(knob.extra ?: return) ?: return
        knob.accept(raw)?.let { values[knob] = it }
    }
}

/** Where the settings show a row, in this order. */
enum class SettingsSection {
    TERMINAL,
    APP,

    /** What is about one host, on its page. */
    HOST,

    /** What nobody has to decide on. */
    ADVANCED,

    /** For testing the app rather than using it. */
    DEVELOPER
}

/** The host whose settings show, and the phone they're on: what a [KnobRow.useful] goes by. */
data class SettingsPlace(
    /** The host is the phone's own VM. */
    val local: Boolean,
    /** As [VisibilityContext.features]. */
    val features: Map<String, Int>? = null,
    /** The phone can run a VM. */
    val runsVms: Boolean = true,
    /** Android's Back is a swipe from the sides. */
    val backGesture: Boolean = false,
    /** As [EngineCapabilities.allCores]. */
    val allCores: Boolean = false
)

/**
 * [knob]'s settings-dialog row. A [toggle] shows the knob as a switch, its
 * values (on, off); [localOnly] shows the row only for a VM the phone can run,
 * as it is about that; [remoteOnly] only for a guest off the phone, as it says
 * what leaves it.
 */
data class KnobRow<T : Any>(
    val knob: Knob<T>,
    val label: String,
    val toggle: Pair<T, T>? = null,
    val localOnly: Boolean = false,
    val remoteOnly: Boolean = false,
    /** By where the knob's value is stored, which isn't always what it is about. */
    val section: SettingsSection = if (knob.perGuest) SettingsSection.HOST else SettingsSection.APP,
    /** What else to know before changing it, on a line of its own. */
    val detail: String? = null,
    /** What an [KnobType.ENUM]'s choices say, by value, where the value capitalised won't do. */
    val choiceLabels: Map<String, String> = emptyMap(),
    /** Whether changing it would do anything there, for a row that isn't always of use. */
    val useful: (SettingsPlace) -> Boolean = { true }
)

/** Those of these rows that show at [place], for a host whose knobs are [visible]. */
fun List<KnobRow<*>>.shown(place: SettingsPlace, visible: (Knob<*>) -> Boolean): List<KnobRow<*>> = filter {
    visible(it.knob) && (if (place.local) !it.remoteOnly else !it.localOnly) && (place.runsVms || !it.localOnly) && it.useful(place)
}

fun Visibility.allows(ctx: VisibilityContext): Boolean = when (this) {
    Visibility.Always -> true
    Visibility.DebugOnly -> ctx.app.debug
    is Visibility.When -> shown(ctx)
}

/**
 * [raw], an extra's value, as this knob's: through [Knob.parse], or else
 * [ofType]. Null leaves the knob unchanged: [Knob.parse] said so, or the value
 * is of the wrong type or outside [Knob.range] or [Knob.values].
 */
fun <T : Any> Knob<T>.accept(raw: Any): T? {
    val p = parse
    val v: T = (if (p != null) p(raw) else ofType(raw)) ?: return null
    return v.takeIf(::inBounds)
}

/** Whether [v] is inside [Knob.range] and [Knob.values], where the knob has them. */
fun <T : Any> Knob<T>.inBounds(v: T): Boolean = (v !is Int || range.let { it == null || v in it }) && (type != KnobType.ENUM || (v as? String) in values)

/** [raw] if it is of [Knob.type]'s value class (a stored value), else null. */
@Suppress("UNCHECKED_CAST") // the type's value class is T's by declaration
fun <T : Any> Knob<T>.ofType(raw: Any): T? = when (type) {
    KnobType.BOOL -> raw as? Boolean
    KnobType.INT -> raw as? Int
    KnobType.STRING, KnobType.ENUM -> raw as? String
} as T?
