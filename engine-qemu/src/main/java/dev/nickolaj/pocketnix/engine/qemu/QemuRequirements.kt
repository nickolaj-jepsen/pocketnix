package dev.nickolaj.pocketnix.engine.qemu

import android.content.Context
import dev.nickolaj.pocketnix.core.Requirement
import java.io.File

/** The engine's executables in nativeLibraryDir, as nix/qemu-android's `jniLibs` names them. */
val QEMU_EXECUTABLES = listOf("libqemu-system-aarch64.so", "libvhost-device-vsock.so")

/**
 * What the QEMU engine needs from the phone. The executables are packaged for
 * arm64 only, so on any other ABI `qemu.executables` is unsatisfied.
 */
fun qemuRequirements(context: Context): List<Requirement> {
    val dir = File(context.applicationInfo.nativeLibraryDir)
    val present = QEMU_EXECUTABLES.all { File(dir, it).isFile }
    return listOf(Requirement("qemu.executables", present, "This app has no QEMU for this phone's CPU: it ships for arm64 only."))
}
