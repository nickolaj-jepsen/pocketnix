package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.agent.RealAgent
import dev.nickolaj.pocketnix.agent.TestSshd
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.engine.remote.SshIdentity
import dev.nickolaj.pocketnix.engine.remote.SshKeys
import java.io.Closeable
import java.security.KeyPair
import java.security.KeyPairGenerator

/**
 * The real agent on a unix socket behind a real sshd, and the app's side of it: a
 * client key that may log in, and a record pinned to the host key. Skips without
 * POCKETNIX_AGENT or POCKETNIX_SSHD, and fails under CI.
 */
internal class SshFixture(config: String = """{"shell":"/bin/sh", "terminal":{"profiles":[{"name":"shell"}]}}""") : Closeable {
    // First: it's what skips without its binary, and the agent would be left running.
    val sshd = TestSshd()
    val agent = RealAgent(config, unix = true)
    val keyPair: KeyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    val identity = SshIdentity(keyPair, "test")
    val keys = SshKeys { identity }

    init {
        sshd.authorize(identity.publicLine)
        sshd.start()
    }

    val record = GuestRecord.Remote(
        id = "desk",
        name = "Desk",
        transport = GuestRecord.Transport.SSH,
        host = "127.0.0.1",
        port = sshd.port,
        user = sshd.user,
        socketPath = agent.socket.path,
        hostKey = sshd.fingerprint()
    )

    override fun close() {
        sshd.close()
        agent.close()
    }
}
