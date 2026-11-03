package dev.nickolaj.pocketnix.engine.remote

import java.io.File
import java.security.GeneralSecurityException
import java.security.KeyPair
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.util.Base64
import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.common.KeyType

/** The app's SSH client key. [mechanism] names where the private half lives; that half never leaves it. */
class SshIdentity(val keyPair: KeyPair, val mechanism: String) {
    /** The `authorized_keys` line for the public half. */
    val publicLine: String get() = sshPublicLine(keyPair.public, KEY_COMMENT)

    /**
     * What a machine's owner adds to `authorized_keys`: socket forwards, and the one
     * command a blank socket path asks with (docs/getting-started.md, "A remote machine").
     */
    val authorizedLine: String get() = "$AUTHORIZED_OPTIONS $publicLine"

    /** OpenSSH's fingerprint of the public half. */
    val fingerprint: String get() = sshFingerprint(keyPair.public)

    private companion object {
        const val KEY_COMMENT = "pocketnix"

        // No permitopen: it can't name a socket, and any at all refuses every socket forward.
        const val AUTHORIZED_OPTIONS = "restrict,port-forwarding"
    }
}

/** Where the app's SSH key comes from. */
fun interface SshKeys {
    /**
     * The key, made on first use; it blocks on the Keystore, so it stays off the main thread.
     *
     * @throws GeneralSecurityException when no mechanism can hold one
     */
    fun identity(): SshIdentity
}

/** The control dump's line for [keys]: the mechanism in use (D35) and the public key's fingerprint. */
fun sshKeyLine(keys: SshKeys): String = runCatching { keys.identity() }.fold(
    { "ssh key=${it.mechanism} fingerprint=${it.fingerprint}" },
    { "ssh key=none reason=${it.javaClass.simpleName}" }
)

/** OpenSSH's `SHA256:` fingerprint of [key], as `ssh-keygen -l` prints it. */
fun sshFingerprint(key: PublicKey): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(blob(key))
    return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
}

/** The `authorized_keys` and `.pub` line for [key]. */
fun sshPublicLine(key: PublicKey, comment: String): String = "${KeyType.fromKey(key)} ${Base64.getEncoder().encodeToString(blob(key))} $comment"

private fun blob(key: PublicKey): ByteArray = Buffer.PlainBuffer().putPublicKey(key).compactData

/** One place an SSH key can live. */
internal interface KeyMechanism {
    val name: String

    /** The key this mechanism already holds, or null. */
    fun load(): KeyPair?

    /** Makes and stores a key. */
    fun generate(): KeyPair

    fun delete()
}

/**
 * The first of [mechanisms] holding a key, or else the first that can make one that
 * signs, its public half written to `id.pub` in [dir] for `adb shell run-as`.
 * Safe from any thread.
 */
internal class ChosenSshKeys(private val dir: File, private val mechanisms: List<KeyMechanism>) : SshKeys {
    private var chosen: SshIdentity? = null

    @Synchronized
    override fun identity(): SshIdentity = chosen ?: choose().also {
        chosen = it
        writePublic(it)
    }

    private fun choose(): SshIdentity {
        for (m in mechanisms) m.load()?.let { return SshIdentity(it, m.name) }
        val failures = mutableListOf<Throwable>()
        for (m in mechanisms) {
            try {
                return SshIdentity(m.generate().also(::selfTest), m.name)
            } catch (e: Exception) {
                // A device's Keystore may offer a curve its KeyMint can't sign with.
                failures += e
                runCatching { m.delete() }
            }
        }
        throw GeneralSecurityException("no SSH key mechanism works").apply { failures.forEach(::addSuppressed) }
    }

    private fun selfTest(pair: KeyPair) {
        val algorithm = if (KeyType.fromKey(pair.public) == KeyType.ED25519) "Ed25519" else "SHA256withECDSA"
        Signature.getInstance(algorithm).run {
            initSign(pair.private)
            update(ByteArray(1))
            sign()
        }
    }

    private fun writePublic(identity: SshIdentity) {
        dir.mkdirs()
        val tmp = File(dir, "$PUBLIC_FILE.tmp")
        tmp.writeText(identity.publicLine + "\n")
        check(tmp.renameTo(File(dir, PUBLIC_FILE))) { "couldn't write $PUBLIC_FILE" }
    }

    companion object {
        const val PUBLIC_FILE = "id.pub"
    }
}
