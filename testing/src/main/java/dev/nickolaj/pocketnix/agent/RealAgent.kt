package dev.nickolaj.pocketnix.agent

import java.io.Closeable
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.junit.Assume.assumeTrue

/**
 * The real Go agent, POCKETNIX_AGENT (which `nix run .#gradle` sets), serving
 * over TCP on loopback, or [unix] on its own socket, the agent.json JSON that [config] returns, given the
 * temporary [dir] this deletes on [close]. Without the binary the calling test
 * is skipped, and under CI it fails instead.
 */
class RealAgent(private val unix: Boolean = false, config: (dir: File) -> String) : Closeable {
    constructor(config: String, unix: Boolean = false) : this(unix, { config })

    private val bin = System.getenv("POCKETNIX_AGENT").orEmpty().also { bin ->
        if (System.getenv("CI") == "true") check(bin.isNotEmpty()) { "POCKETNIX_AGENT must be set under CI" }
        assumeTrue("POCKETNIX_AGENT not set", bin.isNotEmpty())
    }
    val dir: File = Files.createTempDirectory("pocketnix-agent").toFile()
    private val process: Process
    val port = ServerSocket(0).use { it.localPort }
    val dialer = TcpDialer("127.0.0.1", port)

    /** The unix socket a [unix] agent listens on instead of TCP. */
    val socket = File(dir, "agent.sock")

    init {
        File(dir, "agent.json").writeText(config(dir))
        process = ProcessBuilder(
            bin,
            "--config",
            File(dir, "agent.json").path,
            "--listen",
            if (unix) "unix:$socket" else "tcp:127.0.0.1:$port",
            "--no-power",
            "--guest-socket",
            File(dir, "guest.sock").path
        ).redirectErrorStream(true).redirectOutput(File(dir, "agent.log")).start()
        val deadline = System.currentTimeMillis() + 10_000
        while (if (unix) !socket.exists() else runCatching { Socket("127.0.0.1", port).close() }.isFailure) {
            check(System.currentTimeMillis() < deadline) { "agent didn't listen: " + File(dir, "agent.log").readText() }
            Thread.sleep(50)
        }
    }

    override fun close() {
        process.destroy()
        process.waitFor(5, TimeUnit.SECONDS)
        dir.deleteRecursively()
    }
}
