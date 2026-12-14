package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.core.Feature
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.Knob
import dev.nickolaj.pocketnix.core.KnobScope
import dev.nickolaj.pocketnix.core.KnobStorage
import dev.nickolaj.pocketnix.core.KnobType
import dev.nickolaj.pocketnix.core.KnobValues
import dev.nickolaj.pocketnix.core.Visibility
import dev.nickolaj.pocketnix.core.VisibilityContext
import dev.nickolaj.pocketnix.gui.GuiBackends
import dev.nickolaj.pocketnix.terminal.TERMINAL_ENGINES
import dev.nickolaj.pocketnix.terminal.ghostty.GhosttyEngine
import dev.nickolaj.pocketnix.terminal.termux.TermuxEngine
import org.json.JSONObject

/**
 * The app's knobs, each declared once: [Settings] stores them under their ids,
 * [rows] are the settings dialog's, and `ControlActivity` reads their extras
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

    /** Which GUI backend shows a guest that advertises both; [GuiBackends.choose] goes by it. Shown with no features seen, so it can be set on a stopped VM. */
    val guiBackend = Knob(
        "gui.backend",
        KnobType.ENUM,
        GuiBackends.WAYLAND,
        Visibility.When { GuiBackends.offersChoice(it.features) },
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

    /** Off by default: the screen is the phone's biggest battery draw. Set from the ⋮ menu. */
    val keepScreenOn = Knob("keepScreenOn", KnobType.BOOL, false, Visibility.Always, KnobScope.LIVE, perGuest = false, extra = null)

    /** The terminal's text size, set by pinching; 0 before the first pinch. */
    val textSize = Knob("textSize", KnobType.INT, 0, Visibility.Always, KnobScope.LIVE, perGuest = false, extra = null)

    /** The guest's sleep inhibitors may hold a wake lock; off overrides the module. */
    val wakeLocks = Knob("wakeLocks", KnobType.BOOL, true, Visibility.Always, KnobScope.LIVE, perGuest = true, extra = null)

    /** Debug builds: behave as on a phone without AVF, for what a local guest asks and runs on. The local record keeps its engine. */
    val forceNoAvf = Knob("forceNoAvf", KnobType.BOOL, false, Visibility.DebugOnly, KnobScope.BEFORE_BOOT, perGuest = false)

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

    // The knobs that are the app's own, not a feature's.
    private val own: List<Knob<*>> = listOf(memoryMb, cpus, network, guestRam, forceNoAvf, startOnBoot, wakeLocks)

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

    /** The settings dialog's rows, in order. */
    val rows: List<KnobRow<*>> = listOf(
        KnobRow(memoryMb, "Memory (MB)", localOnly = true),
        KnobRow(cpus, "One vCPU per host core", toggle = 0 to 1, localOnly = true),
        KnobRow(network, "Network", localOnly = true),
        KnobRow(startOnBoot, "Start when the phone boots"),
        KnobRow(wakeLocks, "Stay awake while the guest inhibits sleep", localOnly = true),
        KnobRow(guiBackend, "GUI backend"),
        KnobRow(
            terminalEngine,
            "Terminal for new tabs",
            choiceLabels = mapOf(GhosttyEngine.id to "Ghostty (default)", TermuxEngine.id to "Termux (the earlier terminal)")
        ),
        KnobRow(releaseUrl, "Release files URL", developer = true),
        KnobRow(forceNoAvf, "Act as a phone without AVF", developer = true)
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

/**
 * [knob]'s settings-dialog row. A [toggle] shows the knob as a switch, its
 * values (on, off); [onlyWith] shows the row only while that switch is on;
 * [localOnly] only for a guest on the phone, as it sizes the VM there;
 * [remoteOnly] only for a guest off it, as it says what leaves the phone.
 */
data class KnobRow<T : Any>(
    val knob: Knob<T>,
    val label: String,
    val toggle: Pair<T, T>? = null,
    val onlyWith: Knob<Boolean>? = null,
    val localOnly: Boolean = false,
    val remoteOnly: Boolean = false,
    /** For testing the app rather than using it: the settings put it in a section of its own, folded. */
    val developer: Boolean = false,
    /** What an [KnobType.ENUM]'s choices say, by value, where the value capitalised won't do. */
    val choiceLabels: Map<String, String> = emptyMap()
)

/** [rows] as the settings dialog shows them for a guest [local] to the phone, whose knobs are [visible]. */
fun List<KnobRow<*>>.shown(local: Boolean, visible: (Knob<*>) -> Boolean): List<KnobRow<*>> = filter {
    visible(it.knob) && (local || !it.localOnly) && (!local || !it.remoteOnly)
}

/**
 * Consent names an endpoint, not just a guest ID: an edit can point the saved record
 * at a new machine while the old connection is still live. Both must match.
 * [written] discards cached clipboard data before another paste.
 */
fun clipboardOptInKnob(prefs: (String) -> KnobPrefs, live: () -> GuestRecord, written: () -> Unit): Knob<Boolean> = Knob(
    CLIPBOARD_OPT_IN,
    KnobType.BOOL,
    false,
    Visibility.Always,
    KnobScope.LIVE,
    perGuest = true,
    storage = object : KnobStorage<Boolean> {
        override fun read(guest: GuestRecord): Boolean? {
            if (guest !is GuestRecord.Remote) return null
            val granted = prefs(guest.prefsName(Settings.PREFS)).read(CLIPBOARD_OPT_IN, KnobType.STRING) ?: return false
            return granted == machineOf(guest) && granted == machineOf(live())
        }

        override fun write(guest: GuestRecord, value: Boolean) {
            if (guest !is GuestRecord.Remote) return
            val file = prefs(guest.prefsName(Settings.PREFS))
            if (value) file.write(CLIPBOARD_OPT_IN, machineOf(guest)) else file.remove(CLIPBOARD_OPT_IN)
            written()
        }
    }
)

private const val CLIPBOARD_OPT_IN = "clipboard.sync"

/**
 * The remote endpoint and its pin, encoded without delimiter ambiguities. A display-name edit preserves consent.
 */
internal fun machineOf(record: GuestRecord): String {
    if (record !is GuestRecord.Remote) return ""
    return JSONObject()
        .put("transport", record.transport.name)
        .put("host", record.host)
        .put("port", record.port)
        .put("user", record.user)
        .put("socket", record.socketPath)
        .put("key", record.hostKey ?: JSONObject.NULL)
        .toString()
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
