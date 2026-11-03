package dev.nickolaj.pocketnix.engine.remote

import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.Security
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** What a phone's platform lacks comes from BouncyCastle, and only that: this JVM's own providers stand in for the platform's. */
class SshCryptoTest {
    private val edwards = "PocketnixEdwards"

    @Before
    fun install() = SshCrypto.install()

    @Test
    fun aHostsEd25519KeyIsReadAndVerifiedByBouncyCastle() {
        val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val factory = KeyFactory.getInstance("Ed25519")
        assertEquals(edwards, factory.provider.name)
        val hostKey = factory.generatePublic(X509EncodedKeySpec(pair.public.encoded))
        val signature = Signature.getInstance("Ed25519").run {
            initSign(pair.private)
            update(ByteArray(1))
            sign()
        }
        Signature.getInstance("Ed25519").run {
            initVerify(hostKey)
            update(ByteArray(1))
            assertTrue(verify(signature))
            assertEquals(edwards, provider.name)
        }
    }

    /** As a Keystore key must: BouncyCastle's Signature can't use it, and may not be tried first. */
    @Test
    fun aKeyOfAnotherProvidersIsLeftToThatProvider() {
        val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val signer = Signature.getInstance("Ed25519").apply { initSign(pair.private) }
        assertNotEquals(edwards, signer.provider.name)
    }

    @Test
    fun x25519ComesFromOneProviderWhole() {
        val generator = KeyPairGenerator.getInstance("X25519")
        assertEquals(edwards, generator.provider.name)
        val ours = generator.generateKeyPair()
        val theirs = KeyPairGenerator.getInstance("X25519").generateKeyPair()
        val agreement = KeyAgreement.getInstance("X25519").apply {
            init(ours.private)
            doPhase(KeyFactory.getInstance("X25519").generatePublic(X509EncodedKeySpec(theirs.public.encoded)), true)
        }
        assertEquals(edwards, agreement.provider.name)
        assertEquals(32, agreement.generateSecret().size)
    }

    /** Nothing else moves to pure Java, and sshj's forced registration stays off. */
    @Test
    fun theRestStaysThePlatforms() {
        assertNotEquals(edwards, Cipher.getInstance("AES/GCM/NoPadding").provider.name)
        assertNull(Security.getProvider("BC"))
    }
}
