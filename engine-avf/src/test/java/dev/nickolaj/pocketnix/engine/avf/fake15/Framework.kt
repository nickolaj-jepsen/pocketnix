// The shape of android15-release where it differs: network on the outer builder, no balloon, audio or backing files.
@file:Suppress("unused", "UNUSED_PARAMETER", "FunctionName")

package dev.nickolaj.pocketnix.engine.avf.fake15

object World15 {
    var network: Boolean? = null
}

class VirtualMachineConfig private constructor() {
    class Builder(context: android.content.Context) {
        fun setCustomImageConfig(v: Any) = this

        fun setProtectedVm(v: Boolean) = this

        fun setDebugLevel(v: Int) = this

        fun setMemoryBytes(v: Long) = this

        fun setCpuTopology(v: Int) = this

        fun setVmOutputCaptured(v: Boolean) = this

        fun setVmConsoleInputSupported(v: Boolean) = this

        fun setConsoleInputDevice(v: String) = this

        fun setNetworkSupported(v: Boolean) = apply { World15.network = v }

        fun build() = dev.nickolaj.pocketnix.engine.avf.fake17.VirtualMachineConfig.Builder(android.content.ContextWrapper(null)).setProtectedVm(false).build()
    }
}

class VirtualMachineCustomImageConfig private constructor() {
    class Builder {
        fun setName(v: String) = this

        fun setBootloaderPath(v: String) = this

        fun addDisk(v: Disk) = this

        fun setGpuConfig(v: GpuConfig) = this

        fun build() = VirtualMachineCustomImageConfig()
    }

    class Disk private constructor() {
        companion object {
            @JvmStatic fun RWDisk(path: String) = Disk()
        }
    }

    class GpuConfig private constructor() {
        /** With primitive flags, which a build may have. */
        class Builder {
            val flags = HashMap<String, Boolean>()

            fun setBackend(v: String) = this

            fun setContextTypes(v: Array<String>) = this

            fun setRendererUseVulkan(v: Boolean) = apply { flags["vulkan"] = v }

            fun setRendererUseEgl(v: Boolean) = apply { flags["egl"] = v }

            fun setRendererUseGles(v: Boolean) = apply { flags["gles"] = v }

            fun setRendererUseSurfaceless(v: Boolean) = apply { flags["surfaceless"] = v }

            fun build() = GpuConfig()
        }
    }
}
