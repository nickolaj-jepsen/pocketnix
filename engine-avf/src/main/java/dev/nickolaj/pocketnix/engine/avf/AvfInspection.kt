package dev.nickolaj.pocketnix.engine.avf

import dev.nickolaj.pocketnix.core.EngineCapabilities

/**
 * What this phone's AVF declares, from class and member declarations alone. Nothing in AVF runs for it, no class is
 * initialised and no virtmgr starts, as a provider call can arrive before `Application.onCreate`.
 */
internal data class AvfInspection(
    /** `VirtualMachineManager` is there. */
    val manager: Boolean,
    /** The framework's own classes can be seen, though their members may yet be hidden: see [membersVisible]. */
    val framework: Boolean,
    /**
     * `VirtualMachine`'s members can be seen. With [framework] and not this, the hidden-API exemption failed, and
     * nothing else here can be believed.
     */
    val membersVisible: Boolean,
    /** Custom images: what the engine boots. Android 15 and up. */
    val customImage: Boolean,
    /** Per flag of [GPU_FLAGS], the type its setter takes, or null with no setter; null on a phone without GpuConfig. */
    val gpuFlagTypes: List<Class<*>?>?,
    val gpuBackendSetter: Boolean,
    val audio: Boolean,
    val autoMemoryBalloon: Boolean,
    /** The custom builder's `useNetwork` (16 and up), or else the outer builder's `setNetworkSupported` (15). */
    val network: NetworkApi,
    /** All that carrying the guest RAM field relies on is here: [GuestRamTap]. */
    val rawConfigBinder: Boolean
) {
    /** A phone whose AVF the app can't boot a custom image on: Android 14, or one with AVF hidden. */
    val canBoot: Boolean get() = manager && customImage

    /** Why this phone's AVF can't boot the guest, in a person's terms, or null if it can or it has none to speak of. */
    fun whyNotBootable(): String? = when {
        framework && !membersVisible -> "Android is hiding its VM API from this app: the hidden-API exemption failed. See the log."
        manager && !customImage -> "This phone's AVF can't boot a custom image, which takes Android 15 or later."
        else -> null
    }

    /** [EngineCapabilities] as far as this phone goes. With no AVF to read, it says nothing against them. */
    fun narrow(all: EngineCapabilities): EngineCapabilities = if (!framework || !membersVisible) {
        all
    } else {
        all.copy(
            gpu = all.gpu && gpuFlagTypes != null && gpuBackendSetter,
            sound = all.sound && audio,
            reclaim = all.reclaim && autoMemoryBalloon,
            guestRam = all.guestRam?.takeIf { rawConfigBinder }
        )
    }

    /** Nothing was found. */
    companion object {
        val ABSENT = AvfInspection(
            manager = false,
            framework = false,
            membersVisible = false,
            customImage = false,
            gpuFlagTypes = null,
            gpuBackendSetter = false,
            audio = false,
            autoMemoryBalloon = false,
            network = NetworkApi.NONE,
            rawConfigBinder = false
        )
    }
}

internal enum class NetworkApi { CUSTOM_BUILDER, OUTER_BUILDER, NONE }

/** The renderer flags GpuConfig has setters for, in `Caps.gpuFlagTypes`' order. */
internal val GPU_FLAGS = listOf("setRendererUseVulkan", "setRendererUseEgl", "setRendererUseGles", "setRendererUseGlx", "setRendererUseSurfaceless")
