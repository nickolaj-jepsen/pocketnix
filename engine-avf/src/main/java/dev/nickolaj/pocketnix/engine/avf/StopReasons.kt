package dev.nickolaj.pocketnix.engine.avf

/** `VirtualMachineCallback.STOP_REASON_*`, AOSP's values. At 17 the callback passes virtualizationcommon's DeathReason through, whose names go further. */
internal object StopReasons {
    const val VIRTUALIZATION_SERVICE_DIED = -1
    const val KILLED = 1
    const val SHUTDOWN = 3
    const val REBOOT = 5

    private val NAMES = mapOf(
        VIRTUALIZATION_SERVICE_DIED to "VIRTUALIZATION_SERVICE_DIED",
        0 to "INFRASTRUCTURE_ERROR",
        KILLED to "KILLED",
        2 to "UNKNOWN",
        SHUTDOWN to "SHUTDOWN",
        4 to "START_FAILED",
        REBOOT to "REBOOT",
        6 to "CRASH",
        7 to "PVM_FIRMWARE_PUBLIC_KEY_MISMATCH",
        8 to "PVM_FIRMWARE_INSTANCE_IMAGE_CHANGED",
        9 to "BOOTLOADER_PUBLIC_KEY_MISMATCH",
        10 to "BOOTLOADER_INSTANCE_IMAGE_CHANGED",
        11 to "MICRODROID_FAILED_TO_CONNECT_TO_VIRTUALIZATION_SERVICE",
        12 to "MICRODROID_PAYLOAD_HAS_CHANGED",
        13 to "MICRODROID_PAYLOAD_VERIFICATION_FAILED",
        14 to "MICRODROID_INVALID_PAYLOAD_CONFIG",
        15 to "MICRODROID_UNKNOWN_RUNTIME_ERROR",
        16 to "HANGUP",
        17 to "WATCHDOG_REBOOT",
        18 to "HOST_SHUTDOWN"
    )

    /** A reason's name and number, for logs and messages. */
    fun describe(reason: Int): String = "${NAMES[reason] ?: "unknown reason"} ($reason)"
}
