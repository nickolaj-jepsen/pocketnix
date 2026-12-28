package dev.nickolaj.pocketnix.engine.avf

import android.content.ContextWrapper
import android.content.pm.PackageManager
import dev.nickolaj.pocketnix.engine.disk.DiskImage
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RequirementsTest {
    private val dir = Files.createTempDirectory("pocketnix-requirements").toFile()

    /** A phone that has granted [granted] of the app's permissions. */
    private inner class Phone(private val granted: Set<String>) : ContextWrapper(null) {
        override fun getPackageName() = "dev.nickolaj.pocketnix.test"

        override fun getFilesDir(): File = dir

        override fun checkSelfPermission(permission: String) = if (permission in granted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
    }

    private val all = setOf("android.permission.MANAGE_VIRTUAL_MACHINE", "android.permission.USE_CUSTOM_VIRTUAL_MACHINE")

    @After
    fun cleanUp() {
        dir.deleteRecursively()
    }

    private fun unsatisfied(context: ContextWrapper, hasAvf: Boolean = true) = avfRequirements(context, hasAvf).filter { !it.satisfied }.map { it.id }.toSet()

    @Test
    fun avfsGrantsAreUnsatisfiedWithoutThem() {
        val missing = unsatisfied(Phone(granted = emptySet()))
        assertTrue(missing.toString(), "avf.grant.manage" in missing)
        assertTrue(missing.toString(), "avf.grant.custom" in missing)
    }

    @Test
    fun theGrantsAreOneStepOfTheFirstScreen() {
        assertEquals(1, avfRequirements(Phone(granted = emptySet()), hasAvf = true).filter { it.command }.map { it.title }.toSet().size)
    }

    @Test
    fun grantsAFeatureAndADiskSatisfyAvf() {
        File(dir, "disk.img").writeText("")
        assertEquals(emptySet<String>(), unsatisfied(Phone(all)))
    }

    @Test
    fun aPhoneWithTheFeatureThatCantBootIsntSatisfied() {
        val tooOld = FULL_PHONE.copy(customImage = false)
        val feature = avfRequirementsOn(Phone(all), feature = true, tooOld).single { it.id == "avf.feature" }
        assertFalse(feature.satisfied)
    }

    @Test
    fun aMissingDiskOrFeatureIsUnsatisfied() {
        assertEquals(setOf(DiskImage.REQUIREMENT, "avf.feature"), unsatisfied(Phone(all), hasAvf = false))
    }
}
