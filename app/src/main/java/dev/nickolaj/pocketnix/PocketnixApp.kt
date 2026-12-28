package dev.nickolaj.pocketnix

import android.app.Application
import android.content.Context
import android.util.Log
import android.view.KeyEvent
import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.core.AppForeground
import dev.nickolaj.pocketnix.core.AppInfo
import dev.nickolaj.pocketnix.core.EngineCapabilities
import dev.nickolaj.pocketnix.core.Feature
import dev.nickolaj.pocketnix.core.FeatureHost
import dev.nickolaj.pocketnix.core.GuestLifecycle
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.KnobValues
import dev.nickolaj.pocketnix.core.Requirement
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.engine.avf.AvfEngine
import dev.nickolaj.pocketnix.engine.disk.DiskImage
import dev.nickolaj.pocketnix.gui.GuiFeature
import dev.nickolaj.pocketnix.gui.GuiSession
import dev.nickolaj.pocketnix.vmproc.VmHost
import kotlin.reflect.KClass
import kotlinx.coroutines.flow.StateFlow
import org.lsposed.hiddenapibypass.HiddenApiBypass

/**
 * The process's one [Vm], and through it the [FeatureHost] that activities, services and providers reach. In the local VM's
 * own process there's none of that, and only [vmHost].
 */
class PocketnixApp :
    Application(),
    FeatureHost,
    GuestLifecycle {
    // Lazy: the provision provider can be called before onCreate runs.
    val vm: Vm by lazy {
        check(!inVmProcess) { "The app's guests aren't this process's to run." }
        Vm(this)
    }

    /** This is the process that holds the local VM and nothing else of the app's. */
    private val inVmProcess: Boolean by lazy { isVmProcess(getProcessName()) }

    /** The local VM, in the process of its own. It outlives the service that keeps it. */
    internal val vmHost: VmHost by lazy {
        check(inVmProcess) { "The app's own process hosts no VM." }
        VmHost(AppEngines.localEngines(this))
    }

    override val dialer: AgentDialer? get() = vm.features.dialer
    override val control: ControlChannel get() = vm.control
    override val link: StateFlow<ControlChannel.Link> get() = vm.link
    override val engine: StateFlow<EngineCapabilities> get() = vm.active.capabilities
    override val guest: StateFlow<GuestRecord> get() = vm.active.guest
    override val app: AppInfo get() = vm.features.app
    override val knobs: KnobValues get() = vm.settings
    override val appForeground: StateFlow<Boolean> get() = vm.features.appForeground

    override fun shellKey(e: KeyEvent, window: WindowKey, release: (KeyEvent) -> Unit): Boolean = vm.shellKey(e, window, release)

    override fun <T : Feature> feature(type: KClass<T>): T? = vm.feature(type)

    override fun <T : Feature> featureOf(guestId: String, type: KClass<T>): T? = vm.featureOf(guestId, type)

    override val connectedGuests: List<GuestRecord> get() = vm.connectedGuests()

    override val state: StateFlow<VmState> get() = vm.state
    override val status: StateFlow<GuestStatus> get() = vm.status

    override fun startIfReady(): List<Requirement> = vm.startIfReady()

    override val guests: StateFlow<List<GuestRecord>> get() = vm.guests

    override val hostNames: StateFlow<Map<String, String>> get() = vm.hostNames

    override fun activate(id: String): Boolean = vm.activate(id)

    override fun switchBlocked(): String? = vm.switchBlocked()

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        // Here, not in onCreate: content providers run between the two.
        exemptHiddenApis()
    }

    override fun onCreate() {
        super.onCreate()
        // A VM dies with the process that started it: a worker thread's stray exception is logged, not fatal;
        // only the main thread's crashes, as the UI is gone by then anyway.
        val crash = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            if (t === mainLooper.thread) crash?.uncaughtException(t, e) else Log.e("PocketnixApp", "uncaught in ${t.name}; the thread ends, the app stays", e)
        }
        if (inVmProcess) return
        registerActivityLifecycleCallbacks(AppForeground.process)
        // Every entry point runs this, so a stale guest window's card never shows a window that's gone.
        GuiSession.sweep(this)
        DiskImage.sweepParts(this)
    }
}

/** Whether [name] is the process that holds the local VM, as the manifest names `VmHostService`'s. */
internal fun isVmProcess(name: String?): Boolean = name?.endsWith(":vm") == true

/**
 * The process's hidden-API exemptions: every module's prefixes in one list,
 * which each [apply] hands to [applier] whole.
 */
class HiddenApiExemptions(modules: List<List<String>>, private val applier: (List<String>) -> Boolean) {
    /** Every module's prefixes, in module order, each once. */
    val prefixes: List<String> = modules.flatten().distinct()

    /** Exempts [prefixes]; false when [applier] failed or threw. Idempotent and thread-safe. */
    @Synchronized
    fun apply(): Boolean = runCatching { applier(prefixes) }.getOrElse {
        Log.w("PocketnixApp", "hidden API exemption failed", it)
        false
    }
}

// HiddenApiBypass 6.1 adds each call's prefixes to a process-wide set and re-applies the union.
internal val hiddenApis = HiddenApiExemptions(
    listOf(
        AvfEngine.HIDDEN_APIS,
        GuiFeature.HIDDEN_APIS,
        // SelfLimiter's, which release builds don't reach.
        if (BuildConfig.DEBUG) listOf("Landroid/os/ServiceManager;", "Landroid/os/IBinder;", "Landroid/os/ShellCallback;") else emptyList()
    )
) { HiddenApiBypass.addHiddenApiExemptions(*it.toTypedArray()) }

/**
 * Exempts this process from the hidden API checks on what the app reflects
 * on; false when the exemption failed. Idempotent and thread-safe: call it
 * before any hidden API, from any entry point, as a content provider can be
 * called before [PocketnixApp.onCreate].
 */
fun exemptHiddenApis(): Boolean = hiddenApis.apply()
