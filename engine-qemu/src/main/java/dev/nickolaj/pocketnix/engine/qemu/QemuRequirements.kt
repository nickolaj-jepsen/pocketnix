package dev.nickolaj.pocketnix.engine.qemu

import android.content.Context
import dev.nickolaj.pocketnix.core.Requirement
import dev.nickolaj.pocketnix.engine.disk.DiskImage
import java.io.File

internal const val QEMU_EXECUTABLE = "libqemu-system-aarch64.so"
internal const val VSOCK_EXECUTABLE = "libvhost-device-vsock.so"

/** The engine's executables in nativeLibraryDir, as nix/qemu-android's `jniLibs` names them. */
val QEMU_EXECUTABLES = listOf(QEMU_EXECUTABLE, VSOCK_EXECUTABLE)

/** Its firmware, beside them: not ELF, but Android extracts only `lib*.so`. */
const val QEMU_FIRMWARE = "libedk2-aarch64.so"

/** Whether this build carries QEMU for this phone: arm64 only. */
fun qemuAvailable(context: Context): Boolean {
    val dir = File(context.applicationInfo.nativeLibraryDir)
    return (QEMU_EXECUTABLES + QEMU_FIRMWARE).all { File(dir, it).isFile }
}

/** What the QEMU engine needs from the phone: [qemuAvailable], and a disk image ([DiskImage.requirement]). */
fun qemuRequirements(context: Context): List<Requirement> = listOf(
    Requirement("qemu.executables", qemuAvailable(context), "This app has no QEMU for this phone's CPU: it ships for arm64 only.", "An emulator for this CPU"),
    DiskImage.requirement(context)
)
