package dev.nickolaj.pocketnix

import android.app.Application
import android.content.Context
import android.util.Log
import dev.nickolaj.pocketnix.core.AppForeground
import dev.nickolaj.pocketnix.engine.AvfEngine
import dev.nickolaj.pocketnix.engine.DiskImage
import dev.nickolaj.pocketnix.gui.GuiSession
import org.lsposed.hiddenapibypass.HiddenApiBypass

class PocketnixApp : Application() {
    // Lazy: the provision provider can be called before onCreate runs.
    val vm: Vm by lazy { Vm(this) }

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        // Here, not in onCreate: content providers run between the two.
        exemptHiddenApis()
    }

    override fun onCreate() {
        super.onCreate()
        // The VM dies with this process: a worker thread's stray exception is logged, not fatal;
        // only the main thread's crashes, as the UI is gone by then anyway.
        val crash = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            if (t === mainLooper.thread) crash?.uncaughtException(t, e) else Log.e("PocketnixApp", "uncaught in ${t.name}; the thread ends, the app stays", e)
        }
        registerActivityLifecycleCallbacks(AppForeground.process)
        // Every entry point runs this, so a stale guest window's card never shows a window that's gone.
        GuiSession.sweep(this)
        DiskImage.sweepParts(this)
    }
}

val android.content.Context.vm: Vm get() = (applicationContext as PocketnixApp).vm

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
private val hiddenApis = HiddenApiExemptions(
    listOf(
        AvfEngine.HIDDEN_APIS,
        // A keyboard's selected layout is InputManager's hidden API (gui's KeyboardLayouts).
        listOf("Landroid/hardware/input/", "Landroid/view/InputDevice;")
    )
) { HiddenApiBypass.addHiddenApiExemptions(*it.toTypedArray()) }

/**
 * Exempts this process from the hidden API checks on what the app reflects
 * on; false when the exemption failed. Idempotent and thread-safe: call it
 * before any hidden API, from any entry point, as a content provider can be
 * called before [PocketnixApp.onCreate].
 */
fun exemptHiddenApis(): Boolean = hiddenApis.apply()
