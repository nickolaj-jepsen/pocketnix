package dev.nickolaj.pocketnix.core

import android.view.KeyEvent
import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.Wire
import kotlin.reflect.KClass
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject

/**
 * One slice of the app's behaviour around the agent's stream kinds: the
 * streams, control requests, push events, knobs and UI it owns.
 *
 * The host calls [attach] when the guest's link comes up and [detach] when it
 * goes down or the guest stops, on the main thread, and may attach again
 * after a detach. A throw from [attach], [detach] or a handler is contained
 * by the host (`guard`) and logged; it never reaches the process.
 */
interface Feature {
    /** A feature name from nix/wire.nix; also the key of the agent's features map entry this needs, if any. */
    val id: String

    /**
     * Starts the feature against the live link. [scope] is cancelled before
     * [detach]; work launched in it needs no cleanup of its own.
     */
    fun attach(host: FeatureHost, scope: CoroutineScope)

    /**
     * Ends what [attach] started. [closeWindows] is true when the guest's
     * windows end (the guest stopped, or the app switched to another guest)
     * and false when they outlive the link (an agent restart).
     */
    fun detach(closeWindows: Boolean)

    /** The knobs this feature declares; the host stores and exposes their values. */
    val knobs: List<Knob<*>> get() = emptyList()

    /** Debug lines for the control dump, each a complete line; tabs keep their `|<id>| <line>` form. */
    fun dump(): List<String> = emptyList()

    /** Debug metrics for control stats, or null. */
    fun stats(): JSONObject? = null

    /**
     * Agent pushes this feature handles, keyed by the push's `type`. Each
     * type has at most one handler across all features. Called on the main
     * thread, only while attached.
     */
    val events: Map<String, (JSONObject) -> Unit> get() = emptyMap()

    /** What the feature adds to the main screen, null for none. */
    val ui: FeatureUi? get() = null
}

/**
 * What a [Feature] reaches of the app. The application implements it, so
 * activities and providers in feature modules find their feature with
 * `(applicationContext as FeatureHost).feature<T>()`. Every member is safe
 * from any thread and from `attachBaseContext` on, before
 * `Application.onCreate`, since providers are created first; only [shellKey] is
 * the main thread's.
 */
interface FeatureHost {
    /** Dials the active guest's agent; null while no guest runs. */
    val dialer: AgentDialer?

    val control: ControlChannel

    /** The control link; [ControlChannel.Link.Up] carries the agent's features map. */
    val link: StateFlow<ControlChannel.Link>

    /** The active engine's capabilities; they change when the active guest or its engine does. */
    val engine: StateFlow<EngineCapabilities>

    val guest: StateFlow<GuestRecord>

    val app: AppInfo

    /** Knob values for the active guest (per-guest knobs) or the app (the rest). */
    val knobs: KnobValues

    /** True while an activity of ours other than a helper is started: Android lets only a visible app start activities. */
    val appForeground: StateFlow<Boolean>

    /**
     * Offers the shell a key that goes to [window] outside the main screen, before any view there gets it: see [KeyTaker.key].
     * False without a main screen.
     */
    fun shellKey(e: KeyEvent, window: WindowKey, release: (KeyEvent) -> Unit): Boolean

    /** The registered feature of [type], attached or not, or null if this build has none. */
    fun <T : Feature> feature(type: KClass<T>): T?

    /** The registered feature of [type] for guest [guestId], or null when that guest has no live session or feature. */
    fun <T : Feature> featureOf(guestId: String, type: KClass<T>): T? = if (guestId == guest.value.id) feature(type) else null

    /** Guests that currently have a live/connected session (including the focused guest if connected). */
    val connectedGuests: List<GuestRecord> get() = listOf(guest.value)
}

inline fun <reified T : Feature> FeatureHost.feature(): T? = feature(T::class)

inline fun <reified T : Feature> FeatureHost.featureOf(guestId: String): T? = featureOf(guestId, T::class)

private val REPOSITORY = Wire.RELEASE_URL_FORMAT.substringBefore("/releases/")

/** The list of the guides. */
val GUIDE_URL = "$REPOSITORY#docs"

/** The guide to a first install, of a flake too. */
val START_GUIDE_URL = "$REPOSITORY/blob/main/docs/getting-started.md"

/** Build facts a library module can't read from its own BuildConfig. */
data class AppInfo(
    /** The app's version name, e.g. `0.4.0`. */
    val version: String,
    val debug: Boolean
) {
    /** The `app` field of every stream's Hello. */
    val helloName: String get() = "pocketnix $version"
}
