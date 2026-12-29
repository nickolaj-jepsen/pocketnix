package dev.nickolaj.pocketnix.engine.avf

import android.content.Context
import android.content.pm.PackageManager
import android.os.ParcelFileDescriptor
import android.util.Log
import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.agent.AgentStream
import dev.nickolaj.pocketnix.agent.Protocol
import dev.nickolaj.pocketnix.core.EngineCapabilities
import dev.nickolaj.pocketnix.core.GuestRam
import dev.nickolaj.pocketnix.core.GuestRamSpec
import dev.nickolaj.pocketnix.core.Requirement
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.engine.ConsoleLog
import dev.nickolaj.pocketnix.engine.Launched
import dev.nickolaj.pocketnix.engine.VmEngine
import dev.nickolaj.pocketnix.engine.VmSettings
import dev.nickolaj.pocketnix.engine.disk.BootOutcome
import dev.nickolaj.pocketnix.engine.disk.DiskImage
import dev.nickolaj.pocketnix.engine.disk.DiskLock
import dev.nickolaj.pocketnix.engine.disk.LaunchContext
import dev.nickolaj.pocketnix.engine.disk.LifecycleTimings
import dev.nickolaj.pocketnix.engine.disk.LocalBoot
import dev.nickolaj.pocketnix.engine.disk.LocalLauncher
import dev.nickolaj.pocketnix.engine.disk.LocalVmLifecycle
import dev.nickolaj.pocketnix.engine.disk.NO_DISK_MESSAGE
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.flow.StateFlow

/** The memory a guest can run on that the app maps, as the engine needs it. A JVM test has its own, which needs no library. */
internal interface GuestRamSource {
    /** @throws Exception when it can't be made */
    fun create(spec: GuestRamSpec, bytes: Long): ParcelFileDescriptor

    fun backsVm()

    fun mapped(): Boolean

    fun release()
}

private object AppGuestRam : GuestRamSource {
    override fun create(spec: GuestRamSpec, bytes: Long) = GuestRam.create(spec, bytes)

    override fun backsVm() = GuestRam.backsVm()

    override fun mapped() = GuestRam.mapped

    override fun release() = GuestRam.release()
}

/**
 * The guest under Android Virtualization Framework: u-boot from AVF's APEX, and everything else from `DiskImage`'s file.
 * What the phone's AVF offers is found out by looking, in [AvfInspection], and asked through [AvfPlatform].
 */
class AvfEngine internal constructor(
    private val context: Context,
    private val diskReserve: Long,
    platformFor: (Context) -> AvfPlatform,
    private val ram: GuestRamSource,
    timings: LifecycleTimings
) : VmEngine {
    constructor(context: Context, diskReserve: Long) : this(context, diskReserve, ::ReflectivePlatform, AppGuestRam, LifecycleTimings(stopGiveUpMs = STOP_GIVE_UP_MS))

    // Lazy: building an engine touches nothing, on a phone or a JVM.
    private val platform by lazy { platformFor(context) }
    private val refusals = Refusals()
    private val lifecycle = LocalVmLifecycle(TAG, Launcher(), timings, DiskLock.claim(context, ID))

    override val id = ID

    override val capabilities: EngineCapabilities by lazy { platform.inspect().narrow(CAPABILITIES) }

    override val state: StateFlow<VmState> get() = lifecycle.state
    override val dialer: AgentDialer? get() = lifecycle.dialer
    override val launched: Launched? get() = lifecycle.launched
    override val guestReboots: Int get() = lifecycle.guestReboots

    override fun requirements(context: Context): List<Requirement> {
        val feature = runCatching { context.packageManager.hasSystemFeature(SYSTEM_FEATURE) }.getOrDefault(false)
        return avfRequirementsOn(context, feature, platform.inspect())
    }

    override fun start(settings: () -> VmSettings, console: ConsoleLog) = lifecycle.start(settings, console)

    override fun forceStop() = lifecycle.forceStop()

    private inner class Launcher : LocalLauncher {
        override fun launch(settings: VmSettings, console: ConsoleLog, context: LaunchContext): LocalBoot {
            val disk = DiskImage.file(this@AvfEngine.context)
            if (!disk.exists()) throw IOException(NO_DISK_MESSAGE)
            DiskImage.grow(this@AvfEngine.context, disk, DiskImage.hasBalloon(this@AvfEngine.context), diskReserve)

            val manager = platform.manager() ?: throw AvfMissing(noManagerMessage())
            val phone = platform.inspect()
            Log.i(TAG, "this phone's AVF: $phone")
            val capabilities = manager.capabilities()
            if (capabilities != 0 && capabilities and CAPABILITY_NON_PROTECTED_VM == 0) {
                throw IOException("This phone's hypervisor runs protected VMs only, and pocketnix needs a non-protected one.")
            }
            if (settings.network && manager.networkBuiltIn() == false) {
                context.note("\r\n[This phone's AVF was built without networking: the VM has no network.]\r\n")
            }

            while (true) {
                val plan = planLaunch(settings, refusals, phone, disk.path)
                plan.why.forEach { Log.i(TAG, it) }
                try {
                    return attempt(manager, plan, settings, console, context)
                } catch (e: GuestRamNotCarried) {
                    if (!refusals.refuseGuestRam()) throw IOException("The app's memory didn't reach the VM: ${e.message}", e)
                    Log.w(TAG, "guest RAM refused, launching on crosvm's RAM (the GPU isn't to blame)", e)
                    context.note("\r\n[The app's memory didn't reach the VM: starting it on its own RAM.]\r\n")
                } catch (e: VmServiceDied) {
                    // The descriptor can be what killed it, and nothing says otherwise.
                    if (!plan.guestRam || !refusals.refuseGuestRam()) throw e
                    Log.w(TAG, "AVF's service died with guest RAM along, launching without", e)
                    context.note("\r\n[Android's VM service died: starting the VM on its own RAM.]\r\n")
                } catch (e: AvfMissing) {
                    throw e
                } catch (e: AvfConfigFailed) {
                    throw e
                } catch (e: StoredVmUnusable) {
                    throw IOException("The VM stored from before can't be used: ${e.message}", e)
                } catch (e: Exception) {
                    if (context.stopRequested) throw e
                    if (plan.spec.gpu != GpuChoice.GFXSTREAM || !refusals.refuseGpu()) throw e
                    Log.w(TAG, "a GPU launch failed, launching without", e)
                    context.note("\r\n[The VM didn't start with the phone's GPU: starting it without.]\r\n")
                }
            }
        }

        private fun noManagerMessage(): String = platform.inspect().whyNotBootable() ?: "This phone has no Android Virtualization Framework."

        private fun attempt(manager: AvfManager, plan: LaunchPlan, settings: VmSettings, console: ConsoleLog, context: LaunchContext): LocalBoot {
            val backing = if (plan.guestRam) makeRam(plan) else null
            val spec = if (plan.guestRam && backing == null) plan.spec.copy(balloon = true) else plan.spec
            var boot: AvfBoot? = null
            try {
                val vm = openStored(manager, spec)
                boot = AvfBoot(vm, spec, settings, console, context, refusals, ram)
                boot.begin()
                // A stop before the VM runs means no VM runs.
                if (context.stopRequested) throw IOException("stopped before it started")
                vm.run(backing)
                boot.started()
                return boot
            } catch (e: Throwable) {
                boot?.discard() ?: ram.release()
                throw e
            }
        }

        private fun makeRam(plan: LaunchPlan): GuestRamBacking? = try {
            val bytes = plan.spec.memoryMb.toLong() shl 20
            GuestRamBacking(ram.create(RAM, bytes), RAM.base, bytes, plan.spec.memoryMb) { ram.backsVm() }
        } catch (e: Throwable) {
            Log.w(TAG, "no shared memory for guest RAM, so the VM runs on crosvm's", e)
            ram.release()
            null
        }

        /** Every launch runs with its own config; a stored VM that can't take it goes, at most once a launch. */
        private fun openStored(manager: AvfManager, spec: VmSpec): AvfVm = try {
            manager.open(spec)
        } catch (e: StoredVmUnusable) {
            Log.i(TAG, "replacing the stored VM: ${e.message}")
            try {
                manager.delete(spec.name)
            } catch (d: Exception) {
                throw StoredVmUnusable("it can't be removed either (${d.message}). Restart the app and try again.", d)
            }
            manager.open(spec)
        }
    }

    companion object {
        const val ID = "avf"

        /** Whether a phone offers AVF at all. */
        const val SYSTEM_FEATURE = "android.software.virtualization_framework"

        /** What needs a hidden-API exemption. */
        val HIDDEN_APIS = listOf("Landroid/system/virtualmachine/", "Landroid/system/virtualizationservice/")

        /** The guest RAM base is where crosvm's aarch64 RAM starts. */
        internal val RAM = GuestRamSpec(0x8000_0000L)

        /** What AVF can do where the phone doesn't say otherwise: an engine's [capabilities] narrows these by looking. */
        val CAPABILITIES = EngineCapabilities(
            power = true,
            bootMenu = true,
            localDisk = true,
            console = true,
            guestRam = RAM,
            gpu = true,
            sound = true,
            reclaim = true,
            allCores = true
        )

        /** One VM per app. virtmgr names its process after it; `vmProcessPrefix` in go/cmd/pocketnix/install.go relies on that. */
        const val VM_NAME = "pocketnix"

        /** The firmware the app names. `ubootPath` in go/cmd/pocketnix/doctor.go holds the same value. */
        const val UBOOT = "/apex/com.android.virt/etc/u-boot.bin"

        /** `VirtualMachineManager.CAPABILITY_NON_PROTECTED_VM`. `capNonProtectedVM` in go/cmd/pocketnix/doctor.go holds the same value. */
        const val CAPABILITY_NON_PROTECTED_VM = 2

        /** How long a stop waits for the VM's end. `stopDeadline` in go/cmd/pocketnix/install.go has to outlast this and `GRACEFUL_STOP_MS`. */
        private const val STOP_GIVE_UP_MS = 10_000L

        private const val TAG = "AvfEngine"

        /** Whether this app can boot under this phone's AVF: it has the feature, and a custom image is a thing there. */
        fun available(context: Context): Boolean = runCatching { context.packageManager.hasSystemFeature(SYSTEM_FEATURE) }.getOrDefault(false) && ReflectivePlatform(context).inspect().canBoot

        /** Looks at this phone's AVF without running any of it, for `caps`. The caller applies the hidden-API exemption first. */
        fun inspectPhone(context: Context): AvfPhone = ReflectivePlatform(context).let { platform ->
            val manager = runCatching { platform.manager() }.getOrNull()
            val phone = platform.inspect()
            AvfPhone(
                capabilities = manager?.let { m -> runCatching { m.capabilities() }.getOrDefault(0) } ?: 0,
                manager = manager != null,
                gpuFlagTypes = phone.gpuFlagTypes,
                rawConfigBinder = phone.rawConfigBinder,
                autoMemoryBalloon = phone.autoMemoryBalloon
            )
        }
    }
}

/** What `caps` tells of a phone: see `Caps`. */
class AvfPhone(
    /** `VirtualMachineManager.getCapabilities`, 0 with no manager or when the call failed. */
    val capabilities: Int,
    val manager: Boolean,
    /** Per renderer flag, the type its setter takes, or null with no setter; null on a phone without GpuConfig. */
    val gpuFlagTypes: List<Class<*>?>?,
    /** All that carrying the guest RAM field relies on is here. */
    val rawConfigBinder: Boolean,
    val autoMemoryBalloon: Boolean
)

/**
 * What the engine needs of the phone. [hasAvf] says it has the feature and can boot a custom image; [whyNot], if any, why a
 * phone with the feature can't, as nothing would otherwise fail until a launch.
 */
fun avfRequirements(context: Context, hasAvf: Boolean, whyNot: String? = null): List<Requirement> {
    val pkg = context.packageName

    // Of one title, so that the first screen makes them one step. -n, or adb would eat the line pasted after its own.
    fun grant(id: String, permission: String) = Requirement(id, context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED, "adb shell -n pm grant $pkg $permission", "Permission to run VMs", command = true)
    val feature = whyNot ?: "This phone has no Android Virtualization Framework (AVF), which takes a recent Pixel or similar."
    return listOf(
        Requirement("avf.feature", hasAvf, feature, "Virtualization on this phone"),
        grant("avf.grant.manage", "android.permission.MANAGE_VIRTUAL_MACHINE"),
        grant("avf.grant.custom", "android.permission.USE_CUSTOM_VIRTUAL_MACHINE"),
        DiskImage.requirement(context)
    )
}

/** [avfRequirements] on a phone with or without the [feature] that [phone] looks like this: a feature alone boots nothing. */
internal fun avfRequirementsOn(context: Context, feature: Boolean, phone: AvfInspection): List<Requirement> = avfRequirements(context, feature && phone.canBoot, whyNot = if (feature) phone.whyNotBootable() else null)

/** One running VM, or one on its way, and the only holder of what goes with it. */
private class AvfBoot(
    private val vm: AvfVm,
    private val spec: VmSpec,
    settings: VmSettings,
    private val console: ConsoleLog,
    private val context: LaunchContext,
    private val refusals: Refusals,
    private val ram: GuestRamSource
) : LocalBoot,
    AvfCallback {
    @Volatile private var reason: Int? = null

    @Volatile private var lastError: String? = null

    @Volatile private var answered = false

    private val asked = settings

    /** What this launch got, which [release] doesn't change for whoever asks afterwards. */
    @Volatile private var guestRam = false

    /** A launch gave up on this boot and may try again, on a boot of its own. */
    @Volatile private var discarded = false

    // Under this object's lock: `run` hasn't returned, and an end that came meanwhile.
    private var runReturned = false
    private var endDuringRun: Int? = null
    private var pump: ConsolePump? = null
    private var input: OutputStream? = null

    override val dialer = AgentDialer { connect() }

    override val launched: Launched
        get() = Launched(
            gpu = vm.got.gpu.launched,
            gpuAsked = asked.gpu,
            gpuRefused = refusals.gpuRefused,
            guestRam = guestRam,
            virtioSnd = asked.audio && vm.got.audio,
            memoryMb = spec.memoryMb,
            cpus = if (spec.matchHostCpus) 0 else 1
        )

    private fun connect(): AgentStream = vm.connect(Protocol.PORT)

    /** The console, before the VM's first line. Getters block while a `run` holds the VM's lock, so they come first. */
    fun begin() {
        vm.setCallback(this)
        input = try {
            vm.consoleInput()
        } catch (e: Exception) {
            Log.w(TAG, "no console input: $e")
            null
        }
        console.input = input
        pump = ConsolePump(vm.consoleOutput(), console).also { it.start() }
    }

    /** The platform has the VM. An end that came during `run` is judged now that there's a status to judge it by. */
    fun started() {
        guestRam = ram.mapped()
        val end = synchronized(this) {
            runReturned = true
            endDuringRun
        }
        if (end != null) ended(end)
    }

    /** This launch's next try won't be this boot: nothing the platform says of it matters any more. */
    fun discard() {
        discarded = true
        release()
    }

    override fun onError(code: Int, message: String?) {
        Log.w(TAG, "VM error $code: $message")
        if (!message.isNullOrEmpty()) lastError = message
    }

    override fun onStopped(reason: Int) {
        Log.i(TAG, "VM stopped: ${StopReasons.describe(reason)}")
        if (discarded) return
        val waiting = synchronized(this) {
            if (!runReturned) endDuringRun = reason
            !runReturned
        }
        if (!waiting) ended(reason)
    }

    private fun ended(reason: Int) {
        // The platform keeps one object per name, whose one callback can hear a stop of the VM before this one (15 to 16-qpr2 by
        // `executeCallback`, 17 by `setCallback` rebinding the old translator). Callback identity can't tell them apart: this can.
        if (vm.status() == VmStatus.RUNNING) {
            Log.w(TAG, "an end while the VM runs is an earlier VM's: ${StopReasons.describe(reason)}")
            return
        }
        this.reason = reason
        context.exited()
    }

    override fun stop() {
        try {
            vm.stop()
        } catch (e: Exception) {
            Log.w(TAG, "stop: $e")
            // Not running, as it says. No end will come for a VM that's already gone.
            if (vm.status() == VmStatus.STOPPED) ended(StopReasons.KILLED)
        }
    }

    override fun agentAnswered() {
        answered = true
    }

    // Only its end says so. From 16 on `stop` drops the VM, and so its status, whatever crosvm goes on doing.
    override fun stillAlive(): Boolean = reason == null

    override fun outcome(stopRequested: Boolean): BootOutcome {
        val gpuLaunch = vm.got.gpu == GpuChoice.GFXSTREAM
        val reason = reason ?: StopReasons.VIRTUALIZATION_SERVICE_DIED
        return when {
            stopRequested || reason == StopReasons.SHUTDOWN -> {
                // A boot hung by the GPU and a slow boot look the same, and whoever gave up on it shouldn't meet it twice.
                if (stopRequested && gpuLaunch && !answered && refusals.refuseGpu()) Log.w(TAG, "a stop before the agent answered rules the GPU out for this process")
                BootOutcome.Stopped
            }

            reason == StopReasons.REBOOT -> BootOutcome.BootAgain("\r\n[The VM rebooted: booting it again.]\r\n", guestReboot = true)

            gpuLaunch && !answered && refusals.refuseGpu() -> {
                Log.w(TAG, "a GPU boot ended with ${StopReasons.describe(reason)} before its agent answered, booting without")
                BootOutcome.BootAgain("\r\n[The VM died before its agent answered, with the phone's GPU: booting it again without.]\r\n", guestReboot = false)
            }

            else -> {
                if (gpuLaunch) refusals.refuseGpu()
                BootOutcome.Failed(lastError ?: "The VM ended: ${StopReasons.describe(reason)}")
            }
        }
    }

    override fun release() {
        console.input = null
        runCatching { input?.close() }
        pump?.stop()
        ram.release()
    }

    private companion object {
        const val TAG = "AvfEngine"
    }
}

/**
 * Takes the VM's console output to the log. A slow tab may hold this up, which `ConsoleLog` intends, and only this: its
 * own thread, ending by itself soon after [stop] whatever the platform does with its descriptors.
 */
private class ConsolePump(private val source: ConsoleSource, private val console: ConsoleLog) {
    @Volatile private var stopping = false
    private val thread = Thread({ run() }, "avf-console").apply { isDaemon = true }

    fun start() = thread.start()

    fun stop() {
        stopping = true
        source.wake()
    }

    private fun run() {
        val buffer = ByteArray(BUFFER)
        try {
            while (true) {
                // What's already there when it stops is still the VM's output.
                val n = source.read(buffer, !stopping)
                if (n < 0 || (n == 0 && stopping)) break
                if (n > 0) deliver(buffer, n)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "console: $e")
        } finally {
            runCatching { source.close() }
        }
    }

    private fun deliver(buffer: ByteArray, count: Int) {
        try {
            console.append(buffer, 0, count)
        } catch (e: Throwable) {
            // One listener's trouble: the log and the others still want the VM's output.
            Log.w(TAG, "a console listener: $e")
        }
    }

    private companion object {
        const val TAG = "AvfEngine"
        const val BUFFER = 16 * 1024
    }
}
