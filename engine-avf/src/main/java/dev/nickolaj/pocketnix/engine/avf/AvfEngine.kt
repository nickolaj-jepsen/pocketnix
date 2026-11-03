/*
 * Lifecycle and config building ported from Podroid's AvfEngine (GPL-2.0-or-later),
 * Copyright (C) 2024-2026 Podroid contributors.
 */
package dev.nickolaj.pocketnix.engine.avf

import android.content.Context
import android.content.pm.PackageManager
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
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
import dev.nickolaj.pocketnix.engine.disk.DiskImage
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Boots the app's disk image under AVF: AVF's u-boot finds the image's ESP
 * and runs its systemd-boot, so the kernel and command line are the image's.
 * [diskReserve]: [DiskImage.grow]'s reserve.
 */
class AvfEngine(private val context: Context, private val diskReserve: Long) : VmEngine {
    private val _state = MutableStateFlow<VmState>(VmState.Stopped)
    override val state: StateFlow<VmState> = _state.asStateFlow()
    override val id = ID
    override val capabilities = CAPABILITIES

    override fun requirements(context: Context): List<Requirement> = avfRequirements(context, context.packageManager.hasSystemFeature(SYSTEM_FEATURE))

    // Lifecycle work and VM callbacks run here, one at a time.
    private val lifecycle = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "avf-lifecycle") }

    @Volatile private var vm: Any? = null

    // Bumped per launch so a previous VM's late callback can't touch the current one.
    private var generation = 0L

    @Volatile private var stopRequested = false
    private var consoleStreams: Pair<InputStream, OutputStream>? = null

    // The last launch's, for a stop that gets no onStopped to clean up after.
    private var console: ConsoleLog? = null
    private var lastError: String? = null

    // This launch asked for the GPU, and whether its guest's agent has answered a dial.
    private var launchGpu = false

    // This launch's guest RAM is the app's: logged with GPU fallbacks, since either may be what crosvm refused.
    private var launchSharedRam = false

    @Volatile private var agentUp = AtomicBoolean(false)

    // Set once a GPU launch fails in AVF, crashes, or is stopped before its agent
    // answers: later launches in this process go without the GPU, so it can't keep the VM from booting.
    private var gpuRefused = false

    // Set once AVF couldn't take guest RAM in the app's memory: later launches in this process leave it to crosvm.
    private var sharedRamRefused = false

    @Volatile override var launched: Launched? = null
        private set

    // Written on the lifecycle thread only.
    @Volatile override var guestReboots = 0
        private set

    override val dialer: AgentDialer?
        get() = vm?.let { v ->
            val up = agentUp
            AgentDialer {
                // Refused until the guest's agent listens; that's an IOException, not a crash.
                val pfd = try {
                    AvfReflect.connectVsock(v, Protocol.PORT)
                } catch (e: java.lang.reflect.InvocationTargetException) {
                    throw java.io.IOException("connectVsock: ${e.cause?.message}", e.cause)
                }
                up.set(true)
                VsockStream(pfd)
            }
        }

    override fun start(settings: () -> VmSettings, console: ConsoleLog) {
        // Claimed here, not on the lifecycle thread: the foreground service
        // starting alongside stops itself if it still sees Stopped.
        synchronized(this) {
            if (_state.value == VmState.Starting || _state.value == VmState.Running) return
            stopRequested = false
            _state.value = VmState.Starting
        }
        lifecycle.execute { launch(settings, console) }
    }

    private fun launch(settingsOf: () -> VmSettings, console: ConsoleLog) {
        // Read per launch: a guest reboot picks up what changed in Settings since.
        val settings = settingsOf()
        val gen = ++generation
        lastError = null
        this.console = console
        launchGpu = settings.gpu && !gpuRefused
        launchSharedRam = false
        agentUp = AtomicBoolean(false)
        // Failures before AVF sees the config aren't the GPU's.
        var avfTried = false
        try {
            val disk = DiskImage.file(context)
            if (!disk.exists()) throw IllegalStateException("No disk image yet: set it up in the app, or run `pocketnix provision --image …`")
            DiskImage.grow(context, disk, DiskImage.hasBalloon(context), diskReserve)

            val mgr = AvfReflect.manager(context)
            val caps = AvfReflect.capabilities(mgr)
            if (caps != 0 && caps and AvfReflect.CAPABILITY_NON_PROTECTED_VM == 0) {
                throw IllegalStateException("This device's hypervisor only runs protected VMs")
            }
            val shared = shareRam(settings)
            launchSharedRam = shared
            avfTried = true
            val config = buildConfig(disk, settings, gpu = launchGpu, sharedRam = shared)
            val v = runCatching { AvfReflect.getOrCreate(mgr, VM_NAME, config).also { AvfReflect.setConfig(it, config) } }
                .getOrElse {
                    Log.w(TAG, "stored VM config incompatible (${it.message}); recreating")
                    AvfReflect.delete(mgr, VM_NAME)
                    AvfReflect.create(mgr, VM_NAME, config)
                }
            AvfReflect.setCallback(
                v,
                lifecycle,
                AvfReflect.newVmCallback(
                    onError = { code, msg ->
                        Log.e(TAG, "VM error $code: $msg")
                        lastError = "AVF error $code: ${msg ?: "no message"}"
                    },
                    onStopped = { reason -> onStopped(gen, reason, settingsOf, console) }
                )
            )

            val out = AvfReflect.consoleOutput(v)
            val inp = AvfReflect.consoleInput(v)
            consoleStreams = out to inp
            console.input = inp
            Thread({ pump(out, console) }, "avf-console").apply { isDaemon = true }.start()

            if (stopRequested) {
                cleanup(console)
                _state.value = VmState.Stopped
                return
            }
            AvfReflect.run(v)
            vm = v
            launched = Launched(
                gpu = when {
                    launchGpu -> "gfxstream"
                    settings.network -> "2d"
                    else -> "none"
                },
                gpuAsked = settings.gpu,
                gpuRefused = gpuRefused,
                guestRam = GuestRam.mapped,
                virtioSnd = settings.audio
            )
            _state.value = VmState.Running
            Log.i(TAG, "VM running (${settings.memoryMb} MB, cpus=${settings.cpus}, network=${settings.network}, gpu=$launchGpu, guestRam=${GuestRam.mapped}, audio=${settings.audio})")
        } catch (e: Throwable) {
            val cause = (e as? java.lang.reflect.InvocationTargetException)?.cause ?: e
            Log.e(TAG, "VM start failed", cause)
            cleanup(console)
            // Its balloon is off: a VM on crosvm's own RAM must start again with it.
            if (launchSharedRam && generateSequence(e) { it.cause }.any { it is AvfReflect.RawEditFailed }) return withoutSharedRam(settingsOf, console)
            if (launchGpu && avfTried) return withoutGpu(settingsOf, console)
            _state.value = VmState.Failed(cause.message ?: cause.javaClass.simpleName)
        }
    }

    /**
     * Has the VM run on guest RAM in the app's memory, when [settings] want
     * it and AVF lets the config carry it; false leaves the VM as before.
     */
    private fun shareRam(settings: VmSettings): Boolean {
        GuestRam.release()
        if (!settings.guestRam || settings.audio || sharedRamRefused) {
            AvfReflect.editRawConfig(null)
            return false
        }
        val bytes = settings.memoryMb.toLong() shl 20
        val fd = runCatching { GuestRam.create(RAM, bytes) }.getOrElse {
            Log.w(TAG, "guest RAM stays in crosvm", it)
            AvfReflect.editRawConfig(null)
            return false
        }
        // All of RAM: crosvm takes a backed range for a memory region of its own, and a
        // virtio buffer across a region's edge breaks the device.
        val edited = AvfReflect.editRawConfig { raw ->
            check(AvfReflect.rawMemoryMib(raw).toLong() shl 20 == bytes) { "the VM's RAM isn't the ${settings.memoryMb} MiB shared" }
            AvfReflect.addMemoryBackingFile(raw, fd, RAM.base, bytes)
            GuestRam.backsVm()
        }
        if (!edited) GuestRam.release()
        Log.i(TAG, if (edited) "guest RAM in app memory" else "guest RAM stays in crosvm")
        return edited
    }

    private fun withoutSharedRam(settings: () -> VmSettings, console: ConsoleLog) {
        Log.w(TAG, "AVF couldn't take guest RAM in app memory; starting the VM on crosvm's")
        console.append("\r\n[pocketnix: guest RAM stays in crosvm; GUI frames go over the stream]\r\n")
        sharedRamRefused = true
        _state.value = VmState.Starting
        launch(settings, console)
    }

    private fun withoutGpu(settings: () -> VmSettings, console: ConsoleLog) {
        Log.w(TAG, "the VM didn't start with the GPU (guestRam=$launchSharedRam); starting it without")
        console.append("\r\n[pocketnix: the VM didn't start with the phone's GPU; starting it without]\r\n")
        gpuRefused = true
        _state.value = VmState.Starting
        launch(settings, console)
    }

    private fun refuseGpu(console: ConsoleLog) {
        Log.w(TAG, "a GPU run ended unasked (guestRam=$launchSharedRam); the next start goes without the GPU")
        console.append("\r\n[pocketnix: the next start goes without the phone's GPU]\r\n")
        gpuRefused = true
        launched = launched?.copy(gpuRefused = true)
    }

    private fun buildConfig(disk: File, settings: VmSettings, gpu: Boolean, sharedRam: Boolean): Any {
        val custom = AvfReflect.newCustomBuilder()
        AvfReflect.setName(custom, VM_NAME)
        AvfReflect.setBootloaderPath(custom, UBOOT)
        AvfReflect.addDisk(custom, disk.absolutePath, writable = true)
        AvfReflect.setNetworkSupported(custom, settings.network)
        // A GPU config selects full crosvm, which a networked VM needs (see AvfReflect.setGpuConfig).
        if (gpu) {
            AvfReflect.setGpuConfig(custom, AvfReflect.GPU_GFXSTREAM)
        } else if (settings.network) {
            AvfReflect.setGpuConfig(custom, AvfReflect.GPU_2D)
        }
        if (settings.audio) AvfReflect.setAudioConfig(custom)
        // Hands the guest's free pages back to Android while the VM runs; crosvm can't free
        // the app's shared memory, so then the guest keeps what it touched.
        AvfReflect.useAutoMemoryBalloon(custom, !sharedRam)

        val b = AvfReflect.newVmConfigBuilder(context)
        AvfReflect.setProtectedVm(b, false)
        AvfReflect.setMemoryBytes(b, settings.memoryMb.toLong() shl 20)
        AvfReflect.setCpuTopology(b, if (settings.cpus == 1) AvfReflect.CPU_TOPOLOGY_ONE_CPU else AvfReflect.CPU_TOPOLOGY_MATCH_HOST)
        // Console input needs the full debug level.
        AvfReflect.setDebugLevel(b, AvfReflect.DEBUG_LEVEL_FULL)
        // virtio-console runs at memory speed; the PL011 UART manages ~14 KB/s.
        AvfReflect.setConsoleInputDevice(b, "hvc0")
        AvfReflect.setConnectVmConsole(b, false)
        AvfReflect.setVmOutputCaptured(b, true)
        AvfReflect.setVmConsoleInputSupported(b, true)
        AvfReflect.setCustomImageConfig(b, AvfReflect.build(custom))
        return AvfReflect.build(b)
    }

    private fun pump(out: InputStream, console: ConsoleLog) {
        val buf = ByteArray(16 * 1024)
        try {
            while (true) {
                val n = out.read(buf)
                if (n < 0) break
                console.append(buf, 0, n)
            }
        } catch (_: Exception) {
            // The VM stopped and its console closed.
        }
    }

    // On the lifecycle thread (the callback executor).
    private fun onStopped(gen: Long, reason: Int, settings: () -> VmSettings, console: ConsoleLog) {
        if (gen != generation) return
        Log.i(TAG, "VM stopped: ${AvfReasons.stopReason(reason)}")
        cleanup(console)
        when {
            // A guest `reboot` (e.g. into a new generation) stops crosvm; boot it again.
            reason == AvfReasons.STOP_REASON_REBOOT && !stopRequested -> {
                guestReboots++
                console.append("\r\n[pocketnix: the guest rebooted; starting it again]\r\n")
                _state.value = VmState.Starting
                launch(settings, console)
            }

            stopRequested || reason == AvfReasons.STOP_REASON_SHUTDOWN -> {
                // Stopped before its agent answered: the GPU may have hung the boot.
                if (launchGpu && stopRequested && !agentUp.get()) refuseGpu(console)
                _state.value = VmState.Stopped
            }

            // The guest never came up with the GPU: try it without, now.
            launchGpu && !agentUp.get() -> withoutGpu(settings, console)

            else -> {
                if (launchGpu) refuseGpu(console)
                _state.value = VmState.Failed(lastError ?: "The VM stopped: ${AvfReasons.stopReason(reason)}")
            }
        }
    }

    override fun forceStop() {
        stopRequested = true
        lifecycle.execute {
            val v = vm
            if (v == null) {
                if (_state.value != VmState.Starting) _state.value = VmState.Stopped
                return@execute
            }
            runCatching { AvfReflect.stop(v) }.onFailure { Log.w(TAG, "AVF refused stop()", it) }
            val gen = generation
            // onStopped normally follows; don't strand the UI in Running if it doesn't.
            lifecycle.schedule({
                if (gen == generation && vm != null) {
                    Log.w(TAG, "no onStopped after stop(); assuming stopped")
                    generation++
                    console?.let { cleanup(it) }
                    _state.value = VmState.Stopped
                }
            }, 10, TimeUnit.SECONDS)
        }
    }

    private fun cleanup(console: ConsoleLog) {
        vm = null
        GuestRam.release()
        console.input = null
        consoleStreams?.let { (o, i) ->
            runCatching { i.close() }
            runCatching { o.close() }
        }
        consoleStreams = null
    }

    companion object {
        const val ID = "avf"

        /** PackageManager.FEATURE_VIRTUALIZATION_FRAMEWORK, which is @SystemApi. */
        const val SYSTEM_FEATURE = "android.software.virtualization_framework"

        /** The hidden APIs [AvfReflect] reaches: the AVF API is @SystemApi, VirtualMachineCustomImageConfig @hide. */
        val HIDDEN_APIS = listOf("Landroid/system/virtualmachine/", "Landroid/system/virtualizationservice/")

        // Guest RAM starts at crosvm's AARCH64_PHYS_MEM_START.
        private val RAM = GuestRamSpec(base = 0x8000_0000L)

        val CAPABILITIES = EngineCapabilities(
            power = true,
            bootMenu = true,
            localDisk = true,
            console = true,
            guestRam = RAM,
            gpu = true,
            sound = true,
            reclaim = true
        )

        private const val TAG = "AvfEngine"
        private const val VM_NAME = "pocketnix"

        /** AVF's EFI loader: it finds the image's ESP and runs the image's boot loader. */
        private const val UBOOT = "/apex/com.android.virt/etc/u-boot.bin"
    }
}

/**
 * What AVF needs from the phone: the feature ([hasAvf]), the two
 * permissions only adb grants, and a disk image ([DiskImage.requirement]).
 */
internal fun avfRequirements(context: Context, hasAvf: Boolean): List<Requirement> {
    val grant = "from a computer with adb: adb shell pm grant ${context.packageName}"
    return listOf(Requirement("avf.feature", hasAvf, "This phone has no Android Virtualization Framework.")) +
        AVF_PERMISSIONS.map { (id, p) ->
            val granted = context.checkSelfPermission("android.permission.$p") == PackageManager.PERMISSION_GRANTED
            Requirement(id, granted, "Grant $p $grant android.permission.$p")
        } +
        DiskImage.requirement(context)
}

// The permissions `pocketnix provision` grants (go/cmd/pocketnix's avfPermissions), by requirement id.
private val AVF_PERMISSIONS = listOf("avf.grant.manage" to "MANAGE_VIRTUAL_MACHINE", "avf.grant.custom" to "USE_CUSTOM_VIRTUAL_MACHINE")

/** A connected vsock socket; shutdown wakes threads blocked reading it, as close alone may not. */
class VsockStream(private val pfd: ParcelFileDescriptor) : AgentStream {
    private val outPfd = pfd.dup()
    override val input: InputStream = ParcelFileDescriptor.AutoCloseInputStream(pfd)
    override val output: OutputStream = ParcelFileDescriptor.AutoCloseOutputStream(outPfd)

    @Volatile private var closed = false

    override fun shutdownOutput() {
        runCatching { Os.shutdown(outPfd.fileDescriptor, OsConstants.SHUT_WR) }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        runCatching { Os.shutdown(pfd.fileDescriptor, OsConstants.SHUT_RDWR) }
        runCatching { input.close() }
        runCatching { output.close() }
    }
}
