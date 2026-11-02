package dev.nickolaj.pocketnix.terminal

import com.termux.terminal.TerminalBackend
import dev.nickolaj.pocketnix.engine.ConsoleLog

/** A terminal backend showing this console. Its session never ends: the console outlives VM runs. */
fun ConsoleLog.backend(): TerminalBackend = object : TerminalBackend {
    private var attached: ConsoleLog.Sink? = null

    override fun start(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int, sink: TerminalBackend.Sink) {
        val output = ConsoleLog.Sink(sink::onOutput)
        attached = output
        // attach can block on the main thread's draining, so never run it there.
        Thread({ attach(output) }, "console-attach").apply { isDaemon = true }.start()
    }

    override fun write(data: ByteArray, offset: Int, count: Int) {
        val out = input ?: return
        runCatching {
            out.write(data, offset, count)
            out.flush()
        }
    }

    // hvc0 has no window size; `resize` in the console shell sets it.
    override fun resize(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) {}

    override fun close() {
        attached?.let { detach(it) }
    }
}
