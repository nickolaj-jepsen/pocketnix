package dev.nickolaj.pocketnix.engine.remote

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.PublicKey
import java.security.spec.ECGenParameterSpec

private const val PROVIDER = "AndroidKeyStore"

/**
 * The app's SSH key in the Android Keystore, its private half never in the app's
 * memory: Ed25519 where the device's KeyMint has it, else ECDSA P-256, which every
 * one does. The public half goes to `ssh/id.pub` in [filesDir].
 */
fun keystoreSshKeys(filesDir: File): SshKeys = ChosenSshKeys(
    File(filesDir, "ssh"),
    listOf(
        KeystoreMechanism(
            "keystore-ed25519",
            "pocketnix-ssh-ed25519",
            "ed25519",
            KeyProperties.DIGEST_NONE,
            ::Ed25519Public
        ),
        KeystoreMechanism(
            "keystore-ecdsa-p256",
            "pocketnix-ssh-ecdsa-p256",
            "secp256r1",
            KeyProperties.DIGEST_SHA256
        ) { it }
    )
)

private class KeystoreMechanism(
    override val name: String,
    private val alias: String,
    private val curve: String,
    private val digest: String,
    private val public: (PublicKey) -> PublicKey
) : KeyMechanism {
    private fun store() = KeyStore.getInstance(PROVIDER).apply { load(null) }

    override fun load(): KeyPair? {
        val store = store()
        val private = store.getKey(alias, null) as? PrivateKey ?: return null
        return KeyPair(public(store.getCertificate(alias).publicKey), private)
    }

    override fun generate(): KeyPair {
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec(curve))
            .setDigests(digest)
            .build()
        val pair = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER).run {
            initialize(spec)
            generateKeyPair()
        }
        return KeyPair(public(pair.public), pair.private)
    }

    override fun delete() = store().deleteEntry(alias)
}

/** Keystore's key reports an algorithm that sshj's `KeyType` doesn't take for Ed25519; the encoding is the standard one. */
private class Ed25519Public(private val key: PublicKey) : PublicKey {
    override fun getAlgorithm() = "Ed25519"

    override fun getFormat(): String = key.format

    override fun getEncoded(): ByteArray = key.encoded
}
