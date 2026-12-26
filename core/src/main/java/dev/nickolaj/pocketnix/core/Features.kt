package dev.nickolaj.pocketnix.core

import android.util.Log
import android.view.KeyEvent
import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.agent.ControlChannel
import kotlin.reflect.KClass
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * The [FeatureHost] that runs [list]: every feature is attached while the
 * control link is up and the guest runs, and detached when either ends, all
 * on [scope]'s dispatcher (the main thread in the app).
 *
 * - A link that drops while the guest runs detaches with `closeWindows`
 *   false; the guest stopping detaches with true, also after such a drop, so
 *   a feature's detach must do nothing when there is nothing to end.
 * - A link that comes back attaches again.
 * - A feature whose attach throws is detached at once and gets no pushes
 *   until it attaches with a later link; the others attach regardless.
 * - A push goes to the handler of the feature that declares its type, while
 *   that feature is attached; a push no feature declares goes to [unhandled].
 *
 * Throws [IllegalArgumentException] when two features declare one push type.
 */
class Features(
    private val scope: CoroutineScope,
    /** The features in attach order; they detach in reverse. */
    val list: List<Feature>,
    override val control: ControlChannel,
    private val dialerOf: () -> AgentDialer?,
    /** Whether the guest runs. */
    private val running: StateFlow<Boolean>,
    override val engine: StateFlow<EngineCapabilities>,
    override val guest: StateFlow<GuestRecord>,
    override val app: AppInfo,
    override val knobs: KnobValues,
    override val appForeground: StateFlow<Boolean>,
    private val unhandled: (JSONObject) -> Unit = {}
) : FeatureHost {
    override val dialer: AgentDialer? get() = dialerOf()
    override val link: StateFlow<ControlChannel.Link> get() = control.link

    private val handlers: Map<String, Pair<Feature, (JSONObject) -> Unit>> = buildMap {
        for (f in list) {
            for ((type, handle) in f.events) {
                val other = get(type)?.first
                require(other == null) { "push $type has two handlers: ${other?.id} and ${f.id}" }
                put(type, f to handle)
            }
        }
    }

    // The rest is touched only on scope's dispatcher.
    private var up: ControlChannel.Link.Up? = null
    private val attached = LinkedHashMap<Feature, Job>()

    // Features were detached by a drop while the guest ran: its stop still ends their windows.
    private var outlived = false

    init {
        scope.launch { merge(control.link, running).collect { sync() } }
        scope.launch { control.events.collect { dispatch(it) } }
    }

    /** The main screen's shell, while there is one. Main thread only. */
    var shell: Shell? = null
        private set

    /** Makes a main activity's shell. That of an older one, which may not be destroyed yet, ends first: the two would take the strip's pages from each other. */
    fun <S : Shell> newShell(make: () -> S): S {
        guard("the older shell's end") { shell?.dispose() }
        shell = null
        return make().also { shell = it }
    }

    /** [s] ends along with its activity, though the next one may be here already. */
    fun endShell(s: Shell) {
        if (shell === s) shell = null
        s.dispose()
    }

    override fun shellKey(e: KeyEvent, window: WindowKey, release: (KeyEvent) -> Unit): Boolean = guard("the shell's key", false) { shell?.key(e, window, release) == true }

    override fun <T : Feature> feature(type: KClass<T>): T? = list.firstOrNull { type.java.isInstance(it) }?.let { type.java.cast(it) }

    /** Every feature's [Feature.dump] lines, in [list] order. */
    fun dump(): List<String> = list.flatMap { f -> guard("${f.id}'s dump", emptyList()) { f.dump() } }

    private fun sync() {
        val run = running.value
        val target = (control.link.value as? ControlChannel.Link.Up)?.takeIf { run }
        if (target != null && target == up) return
        if (up != null) {
            up = null
            detachAll(closeWindows = !run)
            outlived = run
        } else if (outlived && !run) {
            outlived = false
            detachAll(closeWindows = true)
        }
        if (target != null) {
            up = target
            outlived = false
            for (f in list) attach(f)
        }
    }

    /**
     * Moves the features to another guest, on [scope]'s dispatcher: every one
     * detaches as for a stop, [change] makes the other guest active and returns
     * it, each [GuestScoped] hears of it, and the link that comes next attaches.
     */
    fun switchGuest(change: () -> GuestRecord) {
        up = null
        outlived = false
        detachAll(closeWindows = true)
        val to = change()
        for (f in list) if (f is GuestScoped) guard("${f.id} following the switch") { f.guestChanged(to) }
        sync()
    }

    /** Tells each [GuestScoped] that remote [guest] was removed. */
    fun guestRemoved(guest: GuestRecord) {
        for (f in list) if (f is GuestScoped) guard("${f.id} after a remove") { f.guestRemoved(guest) }
    }

    private fun attach(f: Feature) {
        val job = SupervisorJob(scope.coroutineContext[Job])
        val fs = CoroutineScope(scope.coroutineContext + job + CoroutineExceptionHandler { _, e -> Log.e(TAG, "${f.id} failed", e) })
        attached[f] = job
        val ok = guard("attaching ${f.id}", false) {
            f.attach(this, fs)
            true
        }
        if (!ok) {
            attached.remove(f)
            job.cancel()
            guard("detaching ${f.id} after its failed attach") { f.detach(closeWindows = false) }
        }
    }

    private fun detachAll(closeWindows: Boolean) {
        for (f in list.asReversed()) {
            attached.remove(f)?.cancel()
            guard("detaching ${f.id}") { f.detach(closeWindows) }
        }
    }

    private fun dispatch(ev: JSONObject) {
        // A push may overtake the link's change on its way here.
        sync()
        val type = ev.optString("type")
        val (f, handle) = handlers[type] ?: return guard("agent push $type") { unhandled(ev) }
        if (f in attached) {
            guard("${f.id}'s push $type") { handle(ev) }
        } else {
            Log.w(TAG, "${f.id} isn't attached: dropped its push $type")
        }
    }

    private companion object {
        const val TAG = "Features"
    }
}
