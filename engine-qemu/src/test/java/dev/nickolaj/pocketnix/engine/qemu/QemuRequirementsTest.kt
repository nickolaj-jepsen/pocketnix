package dev.nickolaj.pocketnix.engine.qemu

import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import dev.nickolaj.pocketnix.engine.disk.DiskImage
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

class QemuRequirementsTest {
    private val dir = Files.createTempDirectory("pocketnix-qemu").toFile()

    private val phone = object : ContextWrapper(null) {
        override fun getApplicationInfo() = ApplicationInfo().also { it.nativeLibraryDir = dir.path }

        override fun getFilesDir(): File = dir
    }

    @After
    fun cleanUp() {
        dir.deleteRecursively()
    }

    private fun satisfied() = qemuRequirements(phone).single { it.id == "qemu.executables" }.satisfied

    @Test
    fun anApkWithoutTheExecutablesIsUnavailable() {
        File(dir, "libpocketnix_core.so").writeText("")
        assertEquals(false, satisfied())
    }

    @Test
    fun oneExecutableIsNotEnough() {
        File(dir, "libqemu-system-aarch64.so").writeText("")
        File(dir, "libedk2-aarch64.so").writeText("")
        assertEquals(false, satisfied())
    }

    @Test
    fun noFirmwareIsNotEnough() {
        File(dir, "libqemu-system-aarch64.so").writeText("")
        File(dir, "libvhost-device-vsock.so").writeText("")
        assertEquals(false, satisfied())
    }

    @Test
    fun bothExecutablesAndTheFirmwareMakeItAvailable() {
        File(dir, "libqemu-system-aarch64.so").writeText("")
        File(dir, "libvhost-device-vsock.so").writeText("")
        File(dir, "libedk2-aarch64.so").writeText("")
        assertEquals(true, satisfied())
        assertEquals(true, qemuAvailable(phone))
    }

    @Test
    fun itNeedsTheDiskImage() {
        assertEquals(false, qemuRequirements(phone).single { it.id == DiskImage.REQUIREMENT }.satisfied)
        DiskImage.file(phone).writeText("")
        assertEquals(true, qemuRequirements(phone).single { it.id == DiskImage.REQUIREMENT }.satisfied)
    }
}
