package dev.nickolaj.pocketnix.gui

import android.content.Context
import android.util.Log
import androidx.core.content.edit
import dev.nickolaj.pocketnix.agent.GuiAppSettings
import dev.nickolaj.pocketnix.agent.GuiConfig
import dev.nickolaj.pocketnix.core.GuestRecord
import kotlin.math.min
import kotlin.math.roundToInt
import org.json.JSONObject

/** A window's size preset: its scale is the display's density times [factor] (docs/gui.md, Size). */
enum class SizePreset(val id: String, val label: String, val factor: Float) {
    PHONE("phone", "Phone", 1f),
    COMPACT("compact", "Compact", 0.75f),
    DESKTOP("desktop", "Desktop", 0.5f)
    ;

    companion object {
        fun of(id: String?): SizePreset? = entries.firstOrNull { it.id == id }
    }
}

/** How touches reach a window (docs/gui.md, Input). */
enum class InputMode(val id: String, val label: String) {
    TOUCH("touch", "Touch"),
    POINTER("pointer", "Pointer"),
    TRACKPAD("trackpad", "Trackpad")
    ;

    companion object {
        fun of(id: String?): InputMode? = entries.firstOrNull { it.id == id }
    }
}

/** One app's settings as resolved, and whether the user changed any of them on the phone. */
data class AppChoice(val size: SizePreset, val input: InputMode, val overridden: Boolean)

/** What the user changed for one app; a null field keeps the config's. */
data class AppOverride(val size: SizePreset? = null, val input: InputMode? = null) {
    val empty: Boolean get() = size == null && input == null
}

/** Where the user's changes live. */
interface OverrideStore {
    fun load(): Map<String, AppOverride>

    /** Stores [o] for [app]; null removes it. */
    fun save(app: String, o: AppOverride?)
}

/**
 * Per-app GUI settings: the module's `gui.defaults` and `gui.appDefaults`,
 * under the changes the user made on the phone, per app id. Thread-safe:
 * reads take an immutable snapshot.
 */
class AppSettings(private val store: OverrideStore) {
    @Volatile private var config: GuiConfig? = null

    @Volatile private var overrides: Map<String, AppOverride> = stored()

    private fun stored() = runCatching { store.load() }
        .onFailure { Log.w(TAG, "the stored app settings don't load", it) }.getOrDefault(emptyMap())

    /** Another guest is active: its changes are the store's now, and it has no config yet. */
    fun reload() {
        config = null
        overrides = stored()
        onChange()
    }

    /** Called after every change, the config's included, on the thread that made it. */
    @Volatile var onChange: () -> Unit = {}

    /** The module's settings; null keeps the last ones (the VM is off, and its config with it). */
    fun config(c: GuiConfig?) {
        if (c == null || c == config) return
        config = c
        onChange()
    }

    fun of(app: String): AppChoice {
        val o = overrides[app]
        val c = config
        val d = c?.appDefaults?.get(app)
        return AppChoice(
            size = o?.size ?: pick(d, c?.defaults, SizePreset.PHONE) { SizePreset.of(it.size) },
            input = o?.input ?: pick(d, c?.defaults, InputMode.TOUCH) { InputMode.of(it.input) },
            overridden = o != null
        )
    }

    fun setSize(app: String, size: SizePreset) = change(app) { it.copy(size = size) }

    fun setInput(app: String, input: InputMode) = change(app) { it.copy(input = input) }

    /** Drops the user's changes for [app], which leaves the config's. */
    fun reset(app: String) = change(app) { AppOverride() }

    /**
     * New windows' size factors, as `settings` carries them: the default
     * entry's and those of the apps that differ from it.
     */
    fun factors(): Pair<Float, Map<String, Float>> {
        val default = pick(null, config?.defaults, SizePreset.PHONE) { SizePreset.of(it.size) }.factor
        val ids = config?.appDefaults?.keys.orEmpty() + overrides.keys
        return default to ids.filter { it.isNotEmpty() }.associateWith { of(it).size.factor }.filterValues { it != default }
    }

    private fun change(app: String, edit: (AppOverride) -> AppOverride) {
        synchronized(this) {
            val o = edit(overrides[app] ?: AppOverride()).takeUnless { it.empty }
            if (o == overrides[app]) return
            overrides = if (o == null) overrides - app else overrides + (app to o)
            runCatching { store.save(app, o) }.onFailure { Log.w(TAG, "storing $app's settings failed", it) }
        }
        onChange()
    }

    private inline fun <T : Any> pick(app: GuiAppSettings?, defaults: GuiAppSettings?, builtin: T, field: (GuiAppSettings) -> T?): T = app?.let(field) ?: defaults?.let(field) ?: builtin

    private companion object {
        const val TAG = "AppSettings"
    }
}

/** The user's changes in the active guest's shared preferences: one JSON object per app id. */
class PrefsOverrideStore(private val context: Context, private val guest: () -> GuestRecord) : OverrideStore {
    private val prefs get() = context.getSharedPreferences(guest().prefsName(PREFS), Context.MODE_PRIVATE)

    override fun load(): Map<String, AppOverride> = prefs.all.mapNotNull { (app, v) ->
        val o = runCatching { JSONObject(v as String) }.getOrNull() ?: return@mapNotNull null
        app to AppOverride(SizePreset.of(o.optString("size")), InputMode.of(o.optString("input")))
    }.filter { !it.second.empty }.toMap()

    override fun save(app: String, o: AppOverride?) {
        prefs.edit {
            if (o == null) {
                remove(app)
            } else {
                val j = JSONObject()
                o.size?.let { j.put("size", it.id) }
                o.input?.let { j.put("input", it.id) }
                putString(app, j.toString())
            }
        }
    }

    companion object {
        /** The preference file of the local guest's changes, the base of the others' ([GuestRecord.prefsName]). */
        const val PREFS = "gui-apps"
    }
}

/** The automatic fit (docs/gui.md, Size). */
object WindowFit {
    /**
     * The scale for a [width] × [height] window: [density] × [factor],
     * lowered while the client's logical minimum ([minWidth] × [minHeight],
     * 0 for none) doesn't fit, but not below the Desktop preset's factor of
     * [density] unless the preset itself is lower.
     */
    fun scale(density: Float, factor: Float, width: Int, height: Int, minWidth: Float, minHeight: Float): Float {
        val preferred = density * factor
        val floor = min(preferred, density * SizePreset.DESKTOP.factor)
        var s = preferred
        if (width > 0 && minWidth > 0f) s = min(s, width / minWidth)
        if (height > 0 && minHeight > 0f) s = min(s, height / minHeight)
        return s.coerceAtLeast(floor)
    }

    /**
     * A client's logical size from [pixels] computed at [scale]: xdg sizes
     * are whole logical pixels, and above a scale of 1 the wire's rounding is
     * undone exactly. An answer that moved with the scale would move the fit.
     */
    fun logical(pixels: Int, scale: Float): Float = if (pixels <= 0 || scale <= 0f) 0f else (pixels / scale).roundToInt().coerceAtLeast(1).toFloat()
}

/**
 * A window's scale from one fit to the next. A client's minimum can move with
 * the scale it's given (Firefox's does), so taking each new fit at once never
 * ends: the two chase each other. A new view size or preset is fitted at once;
 * for the same one, only a fit that has held for [SETTLE_MS] counts. The scale
 * goes back up only for a minimum that has become much smaller, and no more
 * once a client has answered that with a larger one.
 */
internal class FitHold {
    /** What the window is fitted to: its view's size, the phone keyboard left out, and the scale its preset gives. */
    data class Basis(val width: Int, val height: Int, val preferred: Float)

    private var basis: Basis? = null
    private var scale = 0f
    private var raisedAt: Long? = null
    private var chased = false

    // The other fit asked for, and since when; 0 for none.
    private var wanted = 0f
    private var since = 0L

    /** The scale to use at [now] (milliseconds) for [fit], what [WindowFit.scale] gives for [basis]. */
    fun scale(basis: Basis, fit: Float, now: Long): Float {
        if (basis != this.basis) {
            this.basis = basis
            scale = fit
            raisedAt = null
            chased = false
            wanted = 0f
        } else if (fit >= scale && (chased || fit < scale * RAISE_WORTH)) {
            wanted = 0f
        } else if (fit != wanted) {
            wanted = fit
            since = now
        } else if (now - since >= SETTLE_MS) {
            if (fit > scale) {
                raisedAt = now
            } else {
                chased = chased || raisedAt?.let { since - it < CHASE_MS } == true
            }
            scale = fit
            wanted = 0f
        }
        return scale
    }

    /** How long after [now] to ask again, while another fit waits to settle; null when none does. */
    fun wait(now: Long): Long? = if (wanted == 0f) null else (since + SETTLE_MS - now).coerceAtLeast(0)

    companion object {
        // Longer than a client takes to lay itself out again at a new scale.
        const val SETTLE_MS = 300L
        const val RAISE_WORTH = 1.1f

        // A larger minimum this soon after a raise is taken for the client's answer to it.
        const val CHASE_MS = 2_000L
    }
}
