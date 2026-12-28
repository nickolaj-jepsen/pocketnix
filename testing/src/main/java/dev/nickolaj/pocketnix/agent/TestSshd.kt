package dev.nickolaj.pocketnix.agent

import java.io.Closeable
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.junit.Assume.assumeTrue

/**
 * An unprivileged OpenSSH sshd on 127.0.0.1 for one test, authenticating only the
 * current user with [authorize]d keys. Opts in through `POCKETNIX_SSHD`, which
 * `nix run .#gradle` sets, with ssh-keygen beside it: without it the test skips, and
 * fails under CI. Its host key is [hostKey], made unless present, so a test can swap it.
 */
class TestSshd : Closeable {
    private val bin = System.getenv("POCKETNIX_SSHD").orEmpty().also { bin ->
        if (System.getenv("CI") == "true") check(bin.isNotEmpty()) { "POCKETNIX_SSHD must be set under CI" }
        assumeTrue("POCKETNIX_SSHD not set", bin.isNotEmpty())
    }
    private val keygen = File(File(bin).parentFile, "ssh-keygen").path
    val dir: File = Files.createTempDirectory("pocketnix-sshd").toFile()
    val hostKey = File(dir, "host_ed25519")
    val log = File(dir, "sshd.log")
    val user: String = System.getProperty("user.name")!!

    /** Where [start] listens. The first [start] moves it where another process took it meanwhile. */
    var port = freePort()
        private set
    private val pidFile = File(dir, "sshd.pid")
    private val authorized = File(dir, "authorized_keys").apply { writeText("") }
    private var proc: Process? = null

    /** Lets [line] (an `authorized_keys` line) log in, in place of the keys before it. */
    fun authorize(line: String) = authorized.writeText("$line\n")

    /** A new host key, for the next [start]. */
    fun newHostKey() {
        hostKey.delete()
        File(hostKey.path + ".pub").delete()
        run(keygen, "-q", "-t", "ed25519", "-N", "", "-f", hostKey.path)
    }

    /** `ssh-keygen -l`'s fingerprint of [file]: the host key's by default. */
    fun fingerprint(file: File = hostKey): String = run(keygen, "-l", "-f", file.path).split(" ")[1]

    /** Listens on [port]; a session's `XDG_RUNTIME_DIR` is [runtimeDir] if given. */
    fun start(runtimeDir: File? = null): TestSshd {
        if (!hostKey.exists()) newHostKey()
        val first = !log.exists()
        while (!listens(runtimeDir)) {
            check(first && "Address already in use" in log.readText()) { "sshd exited: " + log.readText() }
            log.delete()
            port = freePort()
        }
        return this
    }

    /** Starts sshd on [port], and returns whether it listens; false once it exited. Another's sshd may answer there, so its own log says. */
    private fun listens(runtimeDir: File?): Boolean {
        val cfg = File(dir, "sshd_config")
        cfg.writeText(
            """
            ListenAddress 127.0.0.1
            Port $port
            HostKey ${hostKey.path}
            PidFile ${pidFile.path}
            # Not root: no PAM, and our own key files under the temp directory.
            UsePAM no
            StrictModes no
            AuthorizedKeysFile ${authorized.path}
            AuthenticationMethods publickey
            PasswordAuthentication no
            KbdInteractiveAuthentication no
            AllowUsers $user
            AllowStreamLocalForwarding yes
            # "no" also refuses streamlocal: it clears the local admin permissions channel_connect_to_path checks.
            AllowTcpForwarding local
            X11Forwarding no
            PermitTTY no
            LogLevel DEBUG1
            ${runtimeDir?.let { "SetEnv XDG_RUNTIME_DIR=${it.path}" }.orEmpty()}
            """.trimIndent() + "\n"
        )
        val logged = log.length()
        // sshd re-execs itself and its sshd-session by absolute path.
        val started = ProcessBuilder(File(bin).absolutePath, "-D", "-e", "-f", cfg.path)
            .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(log)).start()
        proc = started
        val deadline = System.currentTimeMillis() + START_MS
        fun up() = pidFile.exists() && "Server listening on" in log.readBytes().drop(logged.toInt()).toByteArray().decodeToString()
        while (!up()) {
            if (!started.isAlive) return false
            check(System.currentTimeMillis() < deadline) { "sshd didn't listen: " + log.readText() }
            Thread.sleep(POLL_MS)
        }
        return true
    }

    /** The processes under sshd, by /proc: this module compiles against Android's JDK, which has no ProcessHandle. */
    private fun sessions(): List<String> {
        val parents = File("/proc").listFiles { f -> f.name.all(Char::isDigit) }.orEmpty().mapNotNull { dir ->
            // After the name in parentheses: state, then the parent's pid.
            val parent = runCatching { File(dir, "stat").readText().substringAfterLast(") ").split(" ")[1] }.getOrNull()
            parent?.let { dir.name to it }
        }
        val under = mutableListOf(pidFile.readText().trim())
        var next = 0
        while (next < under.size) under += parents.filter { it.second == under[next] }.map { it.first }.also { next++ }
        return under.drop(1)
    }

    /** Whether a client is connected. */
    fun connected(): Boolean = sessions().isNotEmpty()

    /** Kills the connections' processes, leaving the listener: every client's connection drops at once. */
    fun dropConnections() = signal("-KILL")

    /** Stops or continues the connections' processes, as a hung machine would: they answer nothing. */
    fun freezeConnections(frozen: Boolean) = signal(if (frozen) "-STOP" else "-CONT")

    /** Stops or continues sshd itself: a new connection reaches the kernel's backlog, and gets no answer. */
    fun freezeListener(frozen: Boolean) {
        run("kill", if (frozen) "-STOP" else "-CONT", pidFile.readText().trim())
    }

    private fun signal(signal: String) {
        for (pid in sessions()) runCatching { run("kill", signal, pid) }
    }

    /** Stops the listener and its connections; [start] may run again. */
    fun stop() {
        val running = proc ?: return
        dropConnections()
        running.destroy()
        running.waitFor(STOP_S, TimeUnit.SECONDS)
        proc = null
    }

    override fun close() {
        stop()
        dir.deleteRecursively()
    }

    private fun run(vararg command: String): String {
        val p = ProcessBuilder(*command).redirectErrorStream(true).start()
        val out = p.inputStream.readBytes().decodeToString()
        check(p.waitFor() == 0) { "${command.first()}: $out" }
        return out
    }

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    private companion object {
        const val START_MS = 10_000L
        const val POLL_MS = 20L
        const val STOP_S = 5L
    }
}
