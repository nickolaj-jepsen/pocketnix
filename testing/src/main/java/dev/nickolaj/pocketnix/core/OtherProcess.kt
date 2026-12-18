package dev.nickolaj.pocketnix.core

import java.io.Closeable
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * A JVM of its own on this test's classpath, for what one process of the app sees of another. It runs [main]'s `main` with
 * [args], which calls [serve] once it holds what the test is about; this returns then. It goes with the test's own process.
 */
class OtherProcess(main: Class<*>, vararg args: String) : Closeable {
    private val process = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").path, "-cp", System.getProperty("java.class.path"), main.name, *args)
        .redirectError(ProcessBuilder.Redirect.INHERIT)
        .start()

    private val says = process.inputStream.bufferedReader()

    init {
        val said = says.readLine()
        if (said != READY) {
            kill()
            error("the other process said: $said")
        }
    }

    /** What its [serve] answers. */
    fun ask(): String {
        process.outputStream.run {
            write('\n'.code)
            flush()
        }
        return says.readLine()
    }

    /** Ends it as a crash does, with nothing let go of. */
    fun kill() {
        process.destroyForcibly()
        check(process.waitFor(WAIT_S, TimeUnit.SECONDS)) { "the other process outlived its kill" }
    }

    override fun close() = kill()

    companion object {
        private const val READY = "ready"
        private const val WAIT_S = 10L

        /** For the other process's `main`: says it's ready, then gives [answer] to each [ask], until the test closes it. */
        fun serve(answer: () -> String = { "" }) {
            println(READY)
            while (System.`in`.read() >= 0) println(answer())
        }
    }
}
