package dev.nickolaj.pocketnix.files

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShareableContentTest {
    private val self = "dev.nickolaj.pocketnix"
    private val providers = mapOf("dev.nickolaj.pocketnix.files" to self, "com.other.provider" to "com.other")

    private fun shareable(authority: String?, scheme: String = "content") = shareableContent(scheme, authority, self, providers::get)

    @Test
    fun anotherAppsContentIsShareable() {
        assertTrue(shareable("com.other.provider"))
        assertTrue("with a user, as Android's cross-profile URIs have", shareable("10@com.other.provider"))
    }

    @Test
    fun aProviderHiddenByPackageVisibilityIsAnotherApps() = assertTrue(shareable("com.hidden.provider"))

    @Test
    fun theAppsOwnProviderIsRefused() = assertFalse(shareable("dev.nickolaj.pocketnix.files"))

    @Test
    fun theAppsOwnProviderIsRefusedBehindAUser() {
        assertFalse(shareable("0@dev.nickolaj.pocketnix.files"))
        assertFalse("ContentResolver cuts at the last @", shareable("0@1@dev.nickolaj.pocketnix.files"))
    }

    @Test
    fun anythingButContentIsRefused() {
        assertFalse(shareable(null))
        assertFalse(shareable("", scheme = "file"))
    }
}
