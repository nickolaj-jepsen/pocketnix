package dev.nickolaj.pocketnix.engine.remote

import java.io.File
import java.nio.file.Files
import java.security.GeneralSecurityException
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.util.Base64
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class SshKeysTest {
    private val dir: File = Files.createTempDirectory("ssh-keys").toFile()

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private class Fake(
        override val name: String,
        private var held: KeyPair? = null,
        private val make: () -> KeyPair = { KeyPairGenerator.getInstance("Ed25519").generateKeyPair() }
    ) : KeyMechanism {
        var made = 0
        var deleted = 0

        override fun load() = held

        override fun generate(): KeyPair {
            made++
            return make().also { held = it }
        }

        override fun delete() {
            deleted++
            held = null
        }
    }

    private fun ed25519() = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()

    @Test
    fun theFirstMechanismThatWorksHoldsTheKey() {
        val broken = Fake("broken", make = { throw GeneralSecurityException("no such curve") })
        val works = Fake("works")
        assertEquals("works", ChosenSshKeys(dir, listOf(broken, works)).identity().mechanism)
        assertEquals(1, works.made)
    }

    @Test
    fun aKeyThatCantSignIsDroppedForTheNextMechanism() {
        // Generates, yet the device's KeyMint fails at the first signature.
        val public = ed25519().public
        val unsigning = object : PrivateKey {
            override fun getAlgorithm() = "Ed25519"
            override fun getFormat() = null
            override fun getEncoded() = null
        }
        val cantSign = Fake("cant-sign", make = { KeyPair(public, unsigning) })
        val works = Fake("works")
        assertEquals("works", ChosenSshKeys(dir, listOf(cantSign, works)).identity().mechanism)
        assertEquals(1, cantSign.deleted)
    }

    @Test
    fun aHeldKeyIsKeptOverABetterMechanism() {
        val better = Fake("better")
        val held = ed25519()
        val identity = ChosenSshKeys(dir, listOf(better, Fake("older", held))).identity()
        assertEquals("older", identity.mechanism)
        assertSame(held, identity.keyPair)
        assertEquals("nothing new was made", 0, better.made)
    }

    @Test
    fun nothingWorkingFailsWithoutAKey() {
        val keys = ChosenSshKeys(dir, listOf(Fake("broken", make = { throw GeneralSecurityException("no") })))
        assertTrue(runCatching { keys.identity() }.exceptionOrNull() is GeneralSecurityException)
        assertTrue(sshKeyLine(keys).contains("key=none"))
    }

    /** What a phone's user or `adb shell run-as` reads, and ssh-keygen and sshd take; nothing private. */
    @Test
    fun thePublicFileIsAnAuthorizedKeysLine() {
        val pair = ed25519()
        val identity = ChosenSshKeys(dir, listOf(Fake("held", pair))).identity()
        val file = File(dir, ChosenSshKeys.PUBLIC_FILE)
        assertEquals(identity.publicLine + "\n", file.readText())
        val raw = pair.public.encoded.let { it.copyOfRange(it.size - 32, it.size) }
        val blob = Base64.getDecoder().decode(file.readText().split(" ")[1])
        assertEquals("ssh-ed25519", file.readText().split(" ")[0])
        assertTrue(blob.copyOfRange(blob.size - 32, blob.size).contentEquals(raw))

        val everything = dir.walkTopDown().filter(File::isFile).joinToString { it.readText() }
        assertFalse(everything.contains("PRIVATE"))
        assertFalse(everything.contains(Base64.getEncoder().encodeToString(pair.private.encoded)))
        assertEquals(dir.listFiles()!!.map(File::getName), listOf(ChosenSshKeys.PUBLIC_FILE))
    }

    /** The fingerprint shown is the one `ssh-keygen -l` prints, so a user can check it on the machine. */
    @Test
    fun theFingerprintIsOpenSshs() {
        val sshd = System.getenv("POCKETNIX_SSHD").orEmpty()
        assumeTrue("POCKETNIX_SSHD not set", sshd.isNotEmpty())
        val pair = ed25519()
        val pub = File(dir, "key.pub").apply { writeText(sshPublicLine(pair.public, "test") + "\n") }
        val p = ProcessBuilder(File(File(sshd).parentFile, "ssh-keygen").path, "-l", "-f", pub.path).redirectErrorStream(true).start()
        val out = p.inputStream.readBytes().decodeToString()
        assertEquals(out, 0, p.waitFor())
        assertEquals(out.split(" ")[1], sshFingerprint(pair.public))
    }
}
