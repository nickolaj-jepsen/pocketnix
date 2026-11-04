package dev.nickolaj.pocketnix.engine.avf

import android.content.Context
import android.os.DeadObjectException
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Log
import dev.nickolaj.pocketnix.agent.AgentStream
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.lang.reflect.Field
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/** Finds a class by its name without initialising it. */
internal fun interface ClassSource {
    /** The class, or null if this phone has none. */
    fun find(name: String): Class<*>?
}

/** Where the phone's classes are: the boot class path, which the app's loader goes to. */
private class PhoneClasses(context: Context) : ClassSource {
    private val loader: ClassLoader? = try {
        context.classLoader
    } catch (_: NullPointerException) {
        // A test's context with no base; the boot class path is where the phone's are anyway.
        null
    }

    override fun find(name: String): Class<*>? = try {
        Class.forName(name, false, loader)
    } catch (_: ClassNotFoundException) {
        null
    } catch (_: LinkageError) {
        null
    }
}

/**
 * A method by name, on a class or anything above it, public or not: a member a build moved to a superclass isn't missing.
 * With [params], the first with parameters they accept.
 */
internal fun Class<*>.methodNamed(name: String, params: ((Array<Class<*>>) -> Boolean)? = null): Method? {
    fun Method.fits() = this.name == name && (params == null || params(parameterTypes))
    methods.firstOrNull { it.fits() }?.let { return it }
    var c: Class<*>? = this
    while (c != null) {
        c.declaredMethods.firstOrNull { it.fits() }?.let {
            it.isAccessible = true
            return it
        }
        c = c.superclass
    }
    return null
}

/** A field by name, on a class or anything above it, made accessible. */
internal fun Class<*>.fieldNamed(name: String): Field? {
    var c: Class<*>? = this
    while (c != null) {
        c.declaredFields.firstOrNull { it.name == name }?.let {
            it.isAccessible = true
            return it
        }
        c = c.superclass
    }
    return null
}

/** Calls this, with what it threw coming out as itself. */
internal fun Method.invokeUnwrapped(target: Any?, vararg args: Any?): Any? = try {
    invoke(target, *args)
} catch (e: InvocationTargetException) {
    throw e.targetException
}

private fun isBooleanSetter(types: Array<Class<*>>) = types.size == 1 && (types[0] == Boolean::class.javaPrimitiveType || types[0] == Boolean::class.javaObjectType)

/**
 * [AvfPlatform] on the phone's real API, which the app can't compile against: `android.system.virtualmachine` is
 * `@SystemApi`, and its custom image config `@hide`. All the names it knows are here and in [GuestRamTap].
 *
 * What's required and absent becomes [AvfMissing], naming the member; what's optional is logged, and the launch goes on
 * without it. An incompatibility the platform reports is never read as a missing member, nor the other way round.
 */
internal class ReflectivePlatform(
    private val context: Context,
    private val classes: ClassSource,
    private val systemService: (Class<*>) -> Any? = { context.getSystemService(it) }
) : AvfPlatform {
    constructor(context: Context) : this(context, PhoneClasses(context))

    private val managerClass = classes.find(CLASS_MANAGER)
    private val vmClass = classes.find(CLASS_VM)
    private val configBuilder = classes.find("$CLASS_CONFIG\$Builder")
    private val customImage = classes.find(CLASS_CUSTOM_IMAGE)
    private val customBuilder = classes.find("$CLASS_CUSTOM_IMAGE\$Builder")
    private val gpuBuilder = classes.find("$CLASS_CUSTOM_IMAGE\$GpuConfig\$Builder")
    private val audioBuilder = classes.find("$CLASS_CUSTOM_IMAGE\$AudioConfig\$Builder")
    private val disk = classes.find("$CLASS_CUSTOM_IMAGE\$Disk")
    private val tap = GuestRamTap(classes)

    private val inspection by lazy { look() }

    override fun inspect(): AvfInspection = inspection

    private fun look(): AvfInspection = runCatching {
        // The first thing the hidden-API policy would hide; it hides a member by leaving it out, not by throwing.
        val visible = vmClass?.methodNamed("run") != null
        val flags = gpuBuilder?.let { builder -> GPU_FLAGS.map { flag -> builder.methodNamed(flag, ::isBooleanSetter)?.parameterTypes?.get(0) } }
        AvfInspection(
            manager = managerClass != null,
            framework = vmClass != null,
            membersVisible = visible,
            customImage = customImage != null && customBuilder != null && configBuilder?.methodNamed("setCustomImageConfig") != null,
            gpuFlagTypes = flags,
            gpuBackendSetter = gpuBuilder?.methodNamed("setBackend") != null,
            audio = customBuilder?.methodNamed("setAudioConfig") != null && audioBuilder != null,
            autoMemoryBalloon = customBuilder?.methodNamed("useAutoMemoryBalloon") != null,
            network = when {
                customBuilder?.methodNamed("useNetwork") != null -> NetworkApi.CUSTOM_BUILDER
                configBuilder?.methodNamed("setNetworkSupported") != null -> NetworkApi.OUTER_BUILDER
                else -> NetworkApi.NONE
            },
            rawConfigBinder = tap.available(vmClass)
        )
    }.getOrElse {
        Log.w(TAG, "inspecting AVF: $it")
        AvfInspection.ABSENT
    }

    override fun manager(): AvfManager? {
        val cls = managerClass ?: return null
        val manager = systemService(cls) ?: return null
        return ReflectiveManager(manager)
    }

    private inner class ReflectiveManager(private val manager: Any) : AvfManager {
        override fun capabilities(): Int = try {
            (required(managerClass!!, "getCapabilities").invokeUnwrapped(manager) as? Int) ?: 0
        } catch (e: Exception) {
            Log.w(TAG, "getCapabilities: $e")
            0
        }

        override fun networkBuiltIn(): Boolean? = try {
            val feature = managerClass!!.fieldNamed("FEATURE_NETWORK")?.get(null) as? String
            val check = managerClass.methodNamed("isFeatureEnabled")
            // A virtmgr starts for this; it does for the launch asking anyway.
            if (feature == null || check == null) null else check.invokeUnwrapped(manager, feature) as? Boolean
        } catch (e: Exception) {
            Log.w(TAG, "isFeatureEnabled: $e")
            null
        }

        override fun open(spec: VmSpec): AvfVm {
            val phone = inspect()
            if (!phone.customImage) throw AvfMissing("This phone's AVF can't boot a custom image, which takes Android 15 or later: it has no VirtualMachineCustomImageConfig.")
            val built = try {
                buildConfig(spec, phone)
            } catch (e: AvfMissing) {
                throw e
            } catch (e: Exception) {
                throw AvfConfigFailed(e)
            }
            val vm = try {
                required(managerClass!!, "getOrCreate").invokeUnwrapped(manager, spec.name, built.config)!!
            } catch (e: AvfMissing) {
                throw e
            } catch (e: Exception) {
                val failure = e.platformFailure("getOrCreate")
                throw failure as? VmServiceDied ?: StoredVmUnusable("the stored VM can't be loaded: ${e.message ?: e}", e)
            }
            setConfig(vm, built.config)
            return ReflectiveVm(vm, built.got)
        }

        /** Every launch runs with its own config, also when the VM was stored from before. */
        private fun setConfig(vm: Any, config: Any) {
            val setter = required(vm.javaClass, "setConfig")
            try {
                setter.invokeUnwrapped(vm, config)
            } catch (e: Exception) {
                if (e.isIncompatibleConfig()) throw StoredVmUnusable("it can't take this launch's config: ${e.message}", e)
                throw e.platformFailure("setConfig")
            }
        }

        private fun Exception.isIncompatibleConfig(): Boolean {
            val code = runCatching { javaClass.methodNamed(METHOD_ERROR_CODE)?.invokeUnwrapped(this) as? Int }.getOrNull()
            // Up to 16 the exception has no code, only these words.
            return if (code != null) code == CODE_CONFIG_INCOMPATIBLE else message?.contains("incompatible", ignoreCase = true) == true
        }

        override fun delete(name: String) {
            required(managerClass!!, "delete").invokeUnwrapped(manager, name)
        }
    }

    private class Built(val config: Any, val got: GotConfig)

    private fun buildConfig(spec: VmSpec, phone: AvfInspection): Built {
        val customClass = customBuilder!!
        val outerClass = configBuilder!!
        val custom = customClass.getDeclaredConstructor().newInstance()
        fun set(name: String, vararg args: Any?) = required(customClass, name).invokeUnwrapped(custom, *args)
        set("setName", spec.name)
        set("setBootloaderPath", spec.bootloader)
        val rw = required(disk ?: throw AvfMissing("this phone's custom image config has no Disk"), "RWDisk") { it.size == 1 }
        set("addDisk", rw.invokeUnwrapped(null, spec.disk))

        var network = false
        if (spec.network && phone.network == NetworkApi.CUSTOM_BUILDER) {
            set("useNetwork", true)
            network = true
        }
        val gpu = gpuConfig(spec.gpu)
        if (gpu != null) set("setGpuConfig", gpu)
        val audio = spec.audio && attachAudio(custom)
        val balloon = customClass.methodNamed("useAutoMemoryBalloon")?.let {
            it.invokeUnwrapped(custom, spec.balloon)
            spec.balloon
        } ?: false.also { if (spec.balloon) Log.i(TAG, "this phone's custom builder has no useAutoMemoryBalloon") }

        val image = required(customClass, "build").invokeUnwrapped(custom)

        val outer = outerClass.getConstructor(Context::class.java).newInstance(context)
        fun outerSet(name: String, vararg args: Any?) = required(outerClass, name).invokeUnwrapped(outer, *args)
        outerSet("setCustomImageConfig", image)
        // The framework's build() throws unless this was called, and console input needs full debug.
        outerSet("setProtectedVm", false)
        outerSet("setDebugLevel", DEBUG_LEVEL_FULL)
        outerSet("setMemoryBytes", spec.memoryMb.toLong() shl 20)
        outerSet("setCpuTopology", if (spec.matchHostCpus) CPU_TOPOLOGY_MATCH_HOST else CPU_TOPOLOGY_ONE_CPU)
        outerSet("setVmOutputCaptured", true)
        outerClass.methodNamed("setVmConsoleInputSupported")?.let {
            it.invokeUnwrapped(outer, true)
            // An emulated UART does about 14 KB/s; the virtio console isn't limited.
            outerClass.methodNamed("setConsoleInputDevice")?.invokeUnwrapped(outer, CONSOLE_DEVICE)
        } ?: Log.i(TAG, "this API revision has no console input")
        if (spec.network && phone.network == NetworkApi.OUTER_BUILDER) {
            outerClass.methodNamed("setNetworkSupported")!!.invokeUnwrapped(outer, true)
            network = true
        }
        if (spec.network && !network) Log.w(TAG, "this phone's AVF has no network setter: the guest has no NIC")
        val config = required(outerClass, "build").invokeUnwrapped(outer)!!
        return Built(config, GotConfig(if (gpu == null) GpuChoice.NONE else spec.gpu, audio, network, balloon))
    }

    /** The config for [choice], or null with nothing to attach: a missing backend setter or a refused value goes on with no GPU config. */
    private fun gpuConfig(choice: GpuChoice): Any? {
        if (choice == GpuChoice.NONE) return null
        val builderClass = gpuBuilder ?: return null.also { Log.i(TAG, "this phone has no GpuConfig") }
        return try {
            val builder = builderClass.getDeclaredConstructor().newInstance()
            val backend = builderClass.methodNamed("setBackend") ?: return null.also { Log.w(TAG, "this phone's GpuConfig has no setBackend: no GPU config") }
            if (choice == GpuChoice.GFXSTREAM) {
                backend.invokeUnwrapped(builder, GFXSTREAM_BACKEND)
                for ((flag, on) in GFXSTREAM_FLAGS) {
                    val setter = builderClass.methodNamed(flag, ::isBooleanSetter)
                    if (setter == null) Log.w(TAG, "this phone's GpuConfig has no $flag") else setter.invokeUnwrapped(builder, on)
                }
                builderClass.methodNamed("setContextTypes")?.invokeUnwrapped(builder, GFXSTREAM_CONTEXTS as Any)
                    ?: Log.w(TAG, "this phone's GpuConfig has no setContextTypes")
            } else {
                // A stock Pixel's APEX is reported to run GPU-less VMs on a minimal binary without --net: this avoids it.
                backend.invokeUnwrapped(builder, TWO_D_BACKEND)
            }
            required(builderClass, "build").invokeUnwrapped(builder)
        } catch (e: Exception) {
            Log.w(TAG, "the GPU config was refused: $e")
            null
        }
    }

    /** A speaker, no microphone, which would need `RECORD_AUDIO`. Whether the phone took it. */
    private fun attachAudio(custom: Any): Boolean {
        val builderClass = audioBuilder ?: return false.also { Log.i(TAG, "this phone has no AudioConfig") }
        return try {
            val builder = builderClass.getDeclaredConstructor().newInstance()
            required(builderClass, "setUseSpeaker").invokeUnwrapped(builder, true)
            builderClass.methodNamed("setUseMicrophone")?.invokeUnwrapped(builder, false)
            val audio = required(builderClass, "build").invokeUnwrapped(builder)
            required(customBuilder!!, "setAudioConfig").invokeUnwrapped(custom, audio)
            true
        } catch (e: Exception) {
            Log.w(TAG, "the sound device was refused: $e")
            false
        }
    }

    /** The VM's callbacks, delivered off the binder's threads, on one of this platform's. */
    private val callbackExecutor: Executor by lazy {
        Executors.newSingleThreadExecutor { r -> Thread(r, "avf-callback").apply { isDaemon = true } }
    }

    private inner class ReflectiveVm(private val vm: Any, override val got: GotConfig) : AvfVm {
        private val cls = vm.javaClass

        override fun setCallback(callback: AvfCallback) {
            val type = classes.find(CLASS_CALLBACK) ?: throw AvfMissing("This phone's AVF has no VirtualMachineCallback.")
            val setter = required(cls, "setCallback")
            setter.invokeUnwrapped(vm, callbackExecutor, Proxy.newProxyInstance(type.classLoader, arrayOf(type), CallbackHandler(callback)))
        }

        override fun consoleOutput(): ConsoleSource = PollingConsole(required(cls, "getConsoleOutput").invokeUnwrapped(vm) as InputStream)

        override fun consoleInput(): OutputStream? = (cls.methodNamed("getConsoleInput")?.invokeUnwrapped(vm) as OutputStream?)?.let(::PollingConsoleInput)

        override fun run(ram: GuestRamBacking?) {
            val run = required(cls, "run")
            if (ram == null) {
                invokeRun(run)
            } else {
                tap.run(vm, ram, { invokeRun(run) }, ::stop)
            }
        }

        private fun invokeRun(run: Method) {
            try {
                run.invokeUnwrapped(vm)
            } catch (e: GuestRamNotCarried) {
                throw e
            } catch (e: Exception) {
                throw e.platformFailure("run")
            }
        }

        override fun stop() {
            required(cls, "stop").invokeUnwrapped(vm)
        }

        override fun status(): VmStatus = try {
            if (required(cls, "getStatus").invokeUnwrapped(vm) == STATUS_RUNNING) VmStatus.RUNNING else VmStatus.STOPPED
        } catch (e: Exception) {
            Log.w(TAG, "getStatus: $e")
            VmStatus.UNKNOWN
        }

        override fun connect(port: Long): AgentStream {
            val pfd = try {
                required(cls, "connectVsock").invokeUnwrapped(vm, port) as ParcelFileDescriptor
            } catch (e: IOException) {
                throw e
            } catch (e: Exception) {
                throw IOException("vsock: ${e.message ?: e}", e)
            }
            return try {
                VsockStream(SocketDescriptor(pfd))
            } catch (e: IOException) {
                runCatching { pfd.close() }
                throw e
            }
        }
    }

    /**
     * Stands in for `VirtualMachineCallback`, which the app can't implement directly as it isn't in the SDK. The framework
     * can store it, compare it and call its default methods.
     */
    private class CallbackHandler(private val callback: AvfCallback) : InvocationHandler {
        override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? {
            try {
                when (method.name) {
                    "equals" -> if (method.declaringClass == Any::class.java) return proxy === args?.get(0)
                    "hashCode" -> if (method.declaringClass == Any::class.java) return System.identityHashCode(proxy)
                    "toString" -> if (method.declaringClass == Any::class.java) return "AvfCallback"
                    "onError" -> callback.onError(args?.getOrNull(1) as? Int ?: 0, args?.getOrNull(2) as? String)
                    "onStopped" -> callback.onStopped(args?.getOrNull(1) as? Int ?: StopReasons.VIRTUALIZATION_SERVICE_DIED)
                }
            } catch (e: Throwable) {
                // Whatever this does ends on a platform thread, whose uncaught handler costs the process.
                Log.e(TAG, "a VM callback threw", e)
            }
            return null
        }
    }

    /**
     * The framework's console streams don't own their descriptors, and it keeps those open across runs, so a read would
     * never see the end, and closing wakes nothing. It waits on a pipe of its own too, which [wake] ends.
     */
    private class PollingConsole(private val input: InputStream) : ConsoleSource {
        private val descriptor = (input as? FileInputStream)?.fd
        private val wakePipe = ParcelFileDescriptor.createPipe()

        override fun read(buffer: ByteArray, block: Boolean): Int {
            if (descriptor != null) {
                val output = StructPollfd().apply {
                    fd = descriptor
                    events = OsConstants.POLLIN.toShort()
                }
                val woken = StructPollfd().apply {
                    fd = wakePipe[0].fileDescriptor
                    events = OsConstants.POLLIN.toShort()
                }
                try {
                    Os.poll(arrayOf(output, woken), if (block) -1 else 0)
                } catch (e: ErrnoException) {
                    if (e.errno == OsConstants.EINTR) return 0
                    throw IOException("console poll: ${e.message}", e)
                }
                if (output.revents.toInt() == 0) return 0
            }
            return input.read(buffer)
        }

        override fun wake() {
            // Closing the write end is what poll sees.
            runCatching { wakePipe[1].close() }
        }

        override fun close() {
            runCatching { input.close() }
            runCatching { wakePipe[1].close() }
            runCatching { wakePipe[0].close() }
        }
    }

    /**
     * The console's way in. The framework keeps the pipe's far end open across runs, so a write to a full pipe with no
     * VM to read it would never return: this waits with a timeout, and a close ends it.
     */
    private class PollingConsoleInput(private val out: OutputStream) : OutputStream() {
        private val descriptor = (out as? FileOutputStream)?.fd

        @Volatile private var closed = false

        override fun write(byte: Int) = write(byteArrayOf(byte.toByte()), 0, 1)

        override fun write(buffer: ByteArray, offset: Int, count: Int) {
            var at = offset
            val end = offset + count
            while (at < end) {
                awaitRoom()
                // POLLOUT on a pipe promises this much without blocking.
                val chunk = minOf(end - at, PIPE_ATOMIC)
                out.write(buffer, at, chunk)
                at += chunk
            }
        }

        private fun awaitRoom() {
            if (descriptor == null) return
            val poll = StructPollfd().apply {
                fd = descriptor
                events = OsConstants.POLLOUT.toShort()
            }
            while (true) {
                if (closed) throw IOException("the VM's console is gone")
                try {
                    if (Os.poll(arrayOf(poll), POLL_MS) > 0) return
                } catch (e: ErrnoException) {
                    if (e.errno != OsConstants.EINTR) throw IOException("console poll: ${e.message}", e)
                }
            }
        }

        override fun close() {
            closed = true
        }

        private companion object {
            const val PIPE_ATOMIC = 4096
            const val POLL_MS = 250
        }
    }

    /** The cause in a person's terms: a dead service is its own thing, as its cure is restarting the app. */
    private fun Exception.platformFailure(what: String): Exception {
        var e: Throwable? = this
        while (e != null) {
            if (e is DeadObjectException) return VmServiceDied(this)
            e = e.cause
        }
        return if (this is IOException) this else IOException("AVF's $what failed: ${message ?: this}", this)
    }

    /** A member the code can't go on without. */
    private fun required(cls: Class<*>, name: String, params: ((Array<Class<*>>) -> Boolean)? = null): Method = cls.methodNamed(name, params)
        ?: throw AvfMissing("This phone's AVF has no ${cls.simpleName}.$name: it may be newer or older than the app knows.")

    private companion object {
        const val TAG = "ReflectivePlatform"

        const val CLASS_MANAGER = "android.system.virtualmachine.VirtualMachineManager"
        const val CLASS_VM = "android.system.virtualmachine.VirtualMachine"
        const val CLASS_CONFIG = "android.system.virtualmachine.VirtualMachineConfig"
        const val CLASS_CUSTOM_IMAGE = "android.system.virtualmachine.VirtualMachineCustomImageConfig"
        const val CLASS_CALLBACK = "android.system.virtualmachine.VirtualMachineCallback"

        // AOSP's values, from `VirtualMachineConfig` and `VirtualMachine`, kept out of its class initialisers' reach.
        const val DEBUG_LEVEL_FULL = 1
        const val CPU_TOPOLOGY_ONE_CPU = 0
        const val CPU_TOPOLOGY_MATCH_HOST = 1
        const val CODE_CONFIG_INCOMPATIBLE = 8
        const val STATUS_RUNNING = 1
        const val METHOD_ERROR_CODE = "getCode"
        const val CONSOLE_DEVICE = "hvc0"

        // GpuConfig has no field for these options: virtmgr pastes `backend` into `--gpu=` unchecked (`engine-avf/AGENTS.md` says why).
        const val GFXSTREAM_BACKEND = "gfxstream,fixed-blob-mapping=true,system-blob=true"
        const val TWO_D_BACKEND = "2d"
        val GFXSTREAM_CONTEXTS = arrayOf("gfxstream-vulkan", "gfxstream-composer")
        val GFXSTREAM_FLAGS = listOf("setRendererUseVulkan" to true, "setRendererUseSurfaceless" to true, "setRendererUseEgl" to false, "setRendererUseGles" to false, "setRendererUseGlx" to false)
    }
}
