package dev.nickolaj.pocketnix.engine.avf

import android.os.ParcelFileDescriptor
import android.util.Log
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy

/**
 * Gets `customMemoryBackingFiles` to virtmgr, which the Java config can't express and no public or test API reaches: the
 * framework builds the raw config in `VirtualMachine.run` and passes it straight to `createVm`.
 *
 * It stands in, for one `run`, for the `IVirtualizationService` that the framework's `VirtualizationService` holds in
 * `mBinder`. Everything else about the call is as it would be: arguments and return pass through, and a failure from the
 * service comes out as itself.
 *
 * Where that holder comes from varies by release, and this copes with each:
 * - 16: the `VirtualMachine`'s own final `mVirtualizationService`, from when it was made;
 * - 16-qpr2 and 17: `VirtualizationService.getInstance()` called afresh inside `run`, returning a weakly held instance,
 *   or a new one once the last was collected or virtmgr died. Holding it strongly here covers collection; a virtmgr dying
 *   in between shows as a `createVm` this never saw, which [run] reports as not carried, with the VM stopped.
 *
 * So nothing can carry over: the holder gets its binder back when `run` returns, the stand-in passes everything through
 * once disarmed, and a launch without guest RAM never touches any of this.
 */
internal class GuestRamTap(private val classes: ClassSource) {
    private val serviceClass = classes.find(SERVICE)
    private val binderInterface = classes.find(BINDER)
    private val configClass = classes.find(CONFIG_UNION)
    private val rawClass = classes.find(RAW_CONFIG)
    private val fileClass = classes.find(BACKING_FILE)

    /** Whether all of it is on this phone, by declarations alone. */
    fun available(vmClass: Class<*>?): Boolean = runCatching {
        vmClass != null && serviceClass != null && binderInterface != null && configClass != null && rawClass != null && fileClass != null &&
            serviceClass.fieldNamed(FIELD_BINDER) != null &&
            serviceClass.methodNamed(METHOD_GET_INSTANCE) != null &&
            vmClass.fieldNamed(FIELD_SERVICE) != null &&
            binderInterface.methods.any { it.name == METHOD_CREATE_VM } &&
            configClass.methodNamed(METHOD_GET_TAG) != null &&
            configClass.methodNamed(METHOD_GET_RAW) != null &&
            rawClass.fieldNamed(FIELD_BACKING_FILES) != null &&
            rawClass.fieldNamed(FIELD_MEMORY) != null &&
            listOf("file", "rangeStart", "size").all { fileClass.fieldNamed(it) != null }
    }.getOrDefault(false)

    /**
     * Runs [startVm], the framework's `run` on [vm], with [ram] going along.
     *
     * @throws GuestRamNotCarried when it couldn't: nothing was created, or what was has been stopped by [stopVm]
     */
    fun run(vm: Any, ram: GuestRamBacking, startVm: () -> Unit, stopVm: () -> Unit) {
        val tap = Tap(ram)
        val installed = try {
            install(vm, tap)
        } catch (e: Exception) {
            throw GuestRamNotCarried("the service holder can't be reached: $e", e)
        }
        try {
            startVm()
        } finally {
            tap.disarm()
            installed.forEach { it.restore() }
        }
        if (!tap.carried) {
            runCatching { stopVm() }
            throw GuestRamNotCarried("createVm went by without it: virtmgr may have been replaced")
        }
    }

    private class Installed(private val holder: Any, private val field: java.lang.reflect.Field, private val original: Any) {
        fun restore() {
            runCatching { field.set(holder, original) }.onFailure { Log.w(TAG, "the service holder keeps a disarmed stand-in: $it") }
        }
    }

    private fun install(vm: Any, tap: Tap): List<Installed> {
        val holders = holdersFor(vm)
        if (holders.isEmpty()) throw IllegalStateException("no service holder")
        val field = serviceClass!!.fieldNamed(FIELD_BINDER)!!.apply { isAccessible = true }
        return holders.map { holder ->
            val current = field.get(holder) ?: throw IllegalStateException("no binder")
            val real = (Proxy.isProxyClass(current.javaClass) && Proxy.getInvocationHandler(current) is Tap).let { stale ->
                if (stale) (Proxy.getInvocationHandler(current) as Tap).real else current
            }
            tap.real = real
            field.set(holder, Proxy.newProxyInstance(binderInterface!!.classLoader, arrayOf(binderInterface), tap))
            Installed(holder, field, real)
        }
    }

    private fun holdersFor(vm: Any): List<Any> {
        val onVm = vm.javaClass.fieldNamed(FIELD_SERVICE)!!.apply { isAccessible = true }
        val mine = onVm.get(vm)
        // A final field is what `run` uses, whatever `getInstance` says; it doesn't look it up again.
        if (Modifier.isFinal(onVm.modifiers)) return listOfNotNull(mine)
        val fresh = serviceClass!!.methodNamed(METHOD_GET_INSTANCE)!!.apply { isAccessible = true }.invokeUnwrapped(null)
        return listOfNotNull(fresh, mine).distinct()
    }

    private inner class Tap(private val ram: GuestRamBacking) : InvocationHandler {
        lateinit var real: Any

        @Volatile private var armed = true

        @Volatile var carried = false
            private set

        fun disarm() {
            armed = false
        }

        override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? {
            // Object's methods come here too, and the framework may store this and compare it.
            if (method.declaringClass == Any::class.java) {
                return when (method.name) {
                    "equals" -> proxy === args?.get(0)
                    "hashCode" -> System.identityHashCode(proxy)
                    else -> "GuestRamTap(armed=$armed)"
                }
            }
            if (armed && method.name == METHOD_CREATE_VM) carry(args)
            try {
                return method.invoke(real, *(args ?: emptyArray()))
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        }

        private fun carry(args: Array<out Any?>?) {
            try {
                val config = args?.firstOrNull { configClass!!.isInstance(it) } ?: throw IllegalStateException("no config in createVm")
                val tag = configClass!!.methodNamed(METHOD_GET_TAG)!!.invokeUnwrapped(config)
                val rawTag = configClass.getField(CONSTANT_RAW).get(null)
                if (tag != rawTag) throw IllegalStateException("the config isn't of the raw kind")
                val raw = configClass.methodNamed(METHOD_GET_RAW)!!.invokeUnwrapped(config)!!
                val memoryMib = rawClass!!.fieldNamed(FIELD_MEMORY)!!.getInt(raw)
                // Only all of RAM has no edge a virtio buffer could cross (`engine-avf/AGENTS.md`).
                if (memoryMib != ram.memoryMb) throw IllegalStateException("the config has $memoryMib MiB and the memory is for ${ram.memoryMb}")
                val file = fileClass!!.getDeclaredConstructor().newInstance()
                fileClass.fieldNamed("file")!!.set(file, ram.descriptor as ParcelFileDescriptor)
                fileClass.fieldNamed("rangeStart")!!.setLong(file, ram.base)
                fileClass.fieldNamed("size")!!.setLong(file, ram.bytes)
                val files = java.lang.reflect.Array.newInstance(fileClass, 1)
                java.lang.reflect.Array.set(files, 0, file)
                rawClass.fieldNamed(FIELD_BACKING_FILES)!!.set(raw, files)
            } catch (e: Exception) {
                throw GuestRamNotCarried(e.message ?: e.toString(), e)
            }
            ram.carried()
            carried = true
        }
    }

    private companion object {
        const val TAG = "GuestRamTap"

        const val SERVICE = "android.system.virtualmachine.VirtualizationService"
        const val BINDER = "android.system.virtualizationservice.IVirtualizationService"
        const val CONFIG_UNION = "android.system.virtualizationservice.VirtualMachineConfig"
        const val RAW_CONFIG = "android.system.virtualizationservice.VirtualMachineRawConfig"
        const val BACKING_FILE = "android.system.virtualizationservice.CustomMemoryBackingFile"

        const val FIELD_BINDER = "mBinder"
        const val FIELD_SERVICE = "mVirtualizationService"
        const val FIELD_BACKING_FILES = "customMemoryBackingFiles"
        const val FIELD_MEMORY = "memoryMib"
        const val METHOD_GET_INSTANCE = "getInstance"
        const val METHOD_CREATE_VM = "createVm"
        const val METHOD_GET_TAG = "getTag"
        const val METHOD_GET_RAW = "getRawConfig"
        const val CONSTANT_RAW = "rawConfig"
    }
}
