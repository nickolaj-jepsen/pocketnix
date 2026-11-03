package dev.nickolaj.pocketnix.engine.remote

import java.security.Provider
import java.security.Security
import net.schmizz.sshj.common.SecurityUtils

/**
 * Sets up what sshj's crypto comes from: the platform's, for AES above all, whose
 * Conscrypt uses the CPU's instructions, but for Ed25519 and X25519.
 *
 * Android's Conscrypt has no Ed25519 at all, so a host's `ssh-ed25519` key can't be
 * read or verified, and has X25519 only under names that differ per release.
 * sshj's own BouncyCastle registration would pin every algorithm to a pure-Java
 * provider, and finds the platform's cut-down "BC" under that name on Android.
 */
internal object SshCrypto {
    private const val EDEC = "org.bouncycastle.jcajce.provider.asymmetric.edec"

    // R8 keeps these by name: engine-remote/consumer-rules.pro.
    @Suppress("DEPRECATION")
    private object Edwards : Provider("PocketnixEdwards", 1.0, "BouncyCastle's Ed25519 and X25519") {
        private fun readResolve(): Any = Edwards

        init {
            put("KeyFactory.Ed25519", "$EDEC.KeyFactorySpi\$Ed25519")
            put("Signature.Ed25519", "$EDEC.SignatureSpi\$Ed25519")
            // Not a Keystore key's, nor anyone else's: those go to their own provider's Signature.
            put("Signature.Ed25519 SupportedKeyClasses", "$EDEC.BCEdDSAPublicKey|$EDEC.BCEdDSAPrivateKey")
            put("KeyFactory.X25519", "$EDEC.KeyFactorySpi\$X25519")
            put("KeyPairGenerator.X25519", "$EDEC.KeyPairGeneratorSpi\$X25519")
            put("KeyAgreement.X25519", "$EDEC.KeyAgreementSpi\$X25519")
        }
    }

    private val installed by lazy {
        // Before sshj's first SecurityUtils call.
        SecurityUtils.setRegisterBouncyCastle(false)
        // First: X25519's three parts must come from one provider, and a later release's alias mustn't win one.
        Security.insertProviderAt(Edwards, 1)
    }

    /** Safe to call any number of times, from any thread. */
    fun install() {
        installed
    }
}
