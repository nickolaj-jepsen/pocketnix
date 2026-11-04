// Stand-ins of the shape of AOSP's android.system.virtualmachine at android17-release, written from its API: only the
// members ReflectivePlatform and GuestRamTap go by, so their lookups run on a JVM. Android 16's differences are at the end.
@file:Suppress("unused", "UNUSED_PARAMETER", "FunctionName", "ClassName")

package dev.nickolaj.pocketnix.engine.avf.fake17

import android.os.ParcelFileDescriptor
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.Executor

/** What the stand-ins did and are to do: reset per test. */
object World {
    var capabilities = 3
    var service: VirtualizationService? = null
    var spawned = 0
    var created = ArrayList<VirtualMachineConfigParcel>()
    var lastConfig: VirtualMachineConfig? = null
    var stored: VirtualMachine? = null
    var refuseConfig = false
    var deletes = 0
    var createFailure: Throwable? = null
    var loadFailure: Throwable? = null
    var networkBuiltIn = true
    var replaceServiceBeforeRun = false
    var useSixteen = false
    var rawOnly = true
    var noSetConfig = false
    var deadBinder: Any? = null

    fun reset() {
        capabilities = 3
        service = null
        spawned = 0
        created = ArrayList()
        lastConfig = null
        stored = null
        refuseConfig = false
        deletes = 0
        createFailure = null
        loadFailure = null
        networkBuiltIn = true
        replaceServiceBeforeRun = false
        useSixteen = false
        rawOnly = true
        noSetConfig = false
        deadBinder = null
    }
}

/** A VM of a build that has no `setConfig`. */
class VirtualMachineWithoutSetConfig

class VirtualMachineManager {
    fun getCapabilities(): Int = World.capabilities

    fun getOrCreate(name: String, config: VirtualMachineConfig): Any {
        World.loadFailure?.let { throw it }
        World.lastConfig = config
        if (World.noSetConfig) return VirtualMachineWithoutSetConfig()
        val vm = World.stored ?: (if (World.useSixteen) VirtualMachine16(config) else VirtualMachine(config)).also { World.stored = it as? VirtualMachine }
        return vm
    }

    fun delete(name: String) {
        World.deletes++
        World.stored = null
        World.refuseConfig = false
    }

    fun isFeatureEnabled(feature: String): Boolean = World.networkBuiltIn

    companion object {
        @JvmField val FEATURE_NETWORK = "com.android.kvm.NETWORK"
    }
}

open class VirtualMachine(config: VirtualMachineConfig) {
    private var mConfig = config

    @JvmField protected var mVirtualizationService: VirtualizationService? = null
    private var callback: Any? = null
    private var executor: Executor? = null

    @Volatile private var status = 0
    val input = ByteArrayOutputStream()

    open fun setConfig(config: VirtualMachineConfig): VirtualMachineConfig {
        if (World.refuseConfig) throw VirtualMachineException("incompatible config", VirtualMachineException.CODE_CONFIG_INCOMPATIBLE)
        return mConfig.also { mConfig = config }
    }

    fun setCallback(executor: Executor, callback: VirtualMachineCallback) {
        this.executor = executor
        this.callback = callback
    }

    fun storedCallback(): Any? = callback

    open fun run() {
        if (World.replaceServiceBeforeRun) {
            World.service = null
            World.replaceServiceBeforeRun = false
        }
        val service = serviceForRun()
        mVirtualizationService = service
        val binder = service.getBinder()
        World.createFailure?.let { throw it }
        binder.createVm(VirtualMachineConfigParcel.rawConfig(mConfig.toRaw()), null, null, null, null)
        status = 1
    }

    protected open fun serviceForRun(): VirtualizationService = VirtualizationService.getInstance()

    fun stop() {
        status = 0
    }

    fun getStatus(): Int = status

    fun getConsoleOutput(): InputStream = ByteArrayInputStream(ByteArray(0))

    fun getConsoleInput(): OutputStream = input

    fun connectVsock(port: Long): ParcelFileDescriptor = throw VirtualMachineException("nothing accepts", 3)
}

/** Android 16's: its service fixed from when it was made, as a final field. */
class VirtualMachine16(config: VirtualMachineConfig) {
    private val mVirtualizationService: VirtualizationService = VirtualizationService.getInstance()
    private val raw = config
    private var callback: Any? = null
    var ran = false

    fun setConfig(config: VirtualMachineConfig): VirtualMachineConfig = config

    fun setCallback(executor: Executor, callback: VirtualMachineCallback) {
        this.callback = callback
    }

    fun run() {
        mVirtualizationService.getBinder().createVm(VirtualMachineConfigParcel.rawConfig(raw.toRaw()), null, null, null, null)
        ran = true
    }

    fun holder() = mVirtualizationService

    fun stop() = Unit

    fun getStatus(): Int = if (ran) 1 else 0

    fun getConsoleOutput(): InputStream = ByteArrayInputStream(ByteArray(0))

    fun getConsoleInput(): OutputStream = ByteArrayOutputStream()

    fun connectVsock(port: Long): ParcelFileDescriptor = throw VirtualMachineException("nothing accepts", 3)
}

class VirtualMachineException(message: String, private val code: Int = 0) : Exception(message) {
    fun getCode(): Int = code

    companion object {
        const val CODE_CONFIG_INCOMPATIBLE = 8
    }
}

interface VirtualMachineCallback {
    fun onPayloadStarted(vm: Any)

    fun onPayloadReady(vm: Any)

    fun onPayloadFinished(vm: Any, exitCode: Int)

    fun onError(vm: Any, errorCode: Int, message: String)

    fun onStopped(vm: Any, reason: Int)

    fun onGuestAgentRegistered(vm: Any, agent: Any?) {}
}

class VirtualizationService private constructor() {
    private val mBinder: IVirtualizationService = RealBinder()

    fun getBinder(): IVirtualizationService = mBinder

    companion object {
        @JvmStatic
        fun getInstance(): VirtualizationService = World.service ?: VirtualizationService().also {
            World.spawned++
            World.service = it
        }
    }
}

interface IVirtualizationService {
    fun createVm(config: VirtualMachineConfigParcel, consoleOut: Any?, consoleIn: Any?, log: Any?, dump: Any?): Any

    fun requestShutdown()
}

private class RealBinder : IVirtualizationService {
    override fun createVm(config: VirtualMachineConfigParcel, consoleOut: Any?, consoleIn: Any?, log: Any?, dump: Any?): Any {
        if (World.deadBinder === this) throw RuntimeException(android.os.DeadObjectException())
        World.created.add(config)
        return Any()
    }

    override fun requestShutdown() = Unit
}

/** The AIDL union `android.system.virtualizationservice.VirtualMachineConfig`, as Java's generated code has it. */
class VirtualMachineConfigParcel private constructor(private val tag: Int, private val value: Any) {
    fun getTag(): Int = tag

    fun getRawConfig(): VirtualMachineRawConfig {
        check(tag == rawConfig) { "not raw" }
        return value as VirtualMachineRawConfig
    }

    // Their names are what's being looked up.
    @Suppress("ktlint:standard:property-naming")
    companion object {
        const val appConfig = 0
        const val rawConfig = 1

        fun rawConfig(raw: VirtualMachineRawConfig) = VirtualMachineConfigParcel(rawConfig, raw)

        fun appConfig() = VirtualMachineConfigParcel(appConfig, Any())
    }
}

class VirtualMachineRawConfig {
    @JvmField var memoryMib = 0

    @JvmField var customMemoryBackingFiles: Array<CustomMemoryBackingFile>? = null
}

class CustomMemoryBackingFile {
    @JvmField var file: ParcelFileDescriptor? = null

    @JvmField var rangeStart = 0L

    @JvmField var size = 0L
}

class VirtualMachineConfig private constructor(val builder: Builder) {
    val image get() = builder.customImage as VirtualMachineCustomImageConfig

    fun toRaw() = VirtualMachineRawConfig().apply {
        memoryMib = (builder.memory shr 20).toInt()
        customMemoryBackingFiles = emptyArray()
    }

    class Builder(context: android.content.Context) {
        var customImage: Any? = null
        var protectedSet: Boolean? = null
        var debug = 0
        var memory = 0L
        var topology = -1
        var captured = false
        var input = false
        var device: String? = null

        fun setCustomImageConfig(v: Any) = apply { customImage = v }

        fun setProtectedVm(v: Boolean) = apply { protectedSet = v }

        fun setDebugLevel(v: Int) = apply { debug = v }

        fun setMemoryBytes(v: Long) = apply { memory = v }

        fun setCpuTopology(v: Int) = apply { topology = v }

        fun setVmOutputCaptured(v: Boolean) = apply { captured = v }

        fun setVmConsoleInputSupported(v: Boolean) = apply { input = v }

        fun setConsoleInputDevice(v: String) = apply { device = v }

        fun build(): VirtualMachineConfig {
            checkNotNull(protectedSet) { "setProtectedVm must be called explicitly" }
            check(!input || debug == 1) { "debug level must be FULL to use console input" }
            return VirtualMachineConfig(this)
        }
    }
}

class VirtualMachineCustomImageConfig private constructor(val builder: Builder) {
    class Builder {
        var name: String? = null
        var bootloader: String? = null
        val disks = ArrayList<String>()
        var network: Boolean? = null
        var gpu: GpuConfig? = null
        var balloon: Boolean? = null
        var audio: AudioConfig? = null
        var kernel: String? = null

        fun setName(v: String) = apply { name = v }

        fun setBootloaderPath(v: String) = apply { bootloader = v }

        fun addDisk(v: Disk) = apply { disks += v.path }

        fun useNetwork(v: Boolean) = apply { network = v }

        fun setGpuConfig(v: GpuConfig) = apply { gpu = v }

        fun useAutoMemoryBalloon(v: Boolean) = apply { balloon = v }

        fun setAudioConfig(v: AudioConfig) = apply { audio = v }

        fun build() = VirtualMachineCustomImageConfig(this)
    }

    class Disk private constructor(val path: String) {
        companion object {
            @JvmStatic fun RWDisk(path: String) = Disk(path)

            @JvmStatic fun RWDisk(path: String, id: String) = Disk(path)

            @JvmStatic fun RODisk(path: String) = Disk(path)
        }
    }

    class GpuConfig private constructor(val builder: Builder) {
        class Builder {
            var backend: String? = null
            var contexts: Array<String>? = null
            var vulkan: Boolean? = null
            var egl: Boolean? = null
            var gles: Boolean? = null
            var glx: Boolean? = null
            var surfaceless: Boolean? = null

            fun setBackend(v: String) = apply { backend = v }

            fun setContextTypes(v: Array<String>) = apply { contexts = v }

            fun setRendererUseVulkan(v: java.lang.Boolean) = apply { vulkan = v.booleanValue() }

            fun setRendererUseEgl(v: java.lang.Boolean) = apply { egl = v.booleanValue() }

            fun setRendererUseGles(v: java.lang.Boolean) = apply { gles = v.booleanValue() }

            fun setRendererUseGlx(v: java.lang.Boolean) = apply { glx = v.booleanValue() }

            fun setRendererUseSurfaceless(v: java.lang.Boolean) = apply { surfaceless = v.booleanValue() }

            fun build() = GpuConfig(this)
        }
    }

    class AudioConfig private constructor(val builder: Builder) {
        class Builder {
            var speaker = false
            var microphone: Boolean? = null

            fun setUseSpeaker(v: Boolean) = apply { speaker = v }

            fun setUseMicrophone(v: Boolean) = apply { microphone = v }

            fun build() = AudioConfig(this)
        }
    }
}
