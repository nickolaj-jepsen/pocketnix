package dev.nickolaj.pocketnix.terminal.termux

import com.termux.terminal.TerminalBackend as TermuxBackend
import dev.nickolaj.pocketnix.terminal.TerminalBackend

/** [this] as the vendored session wants a backend. */
internal fun TerminalBackend.forTermux(): TermuxBackend = object : TermuxBackend {
    override fun start(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int, sink: TermuxBackend.Sink) = this@forTermux.start(
        columns,
        rows,
        cellWidthPixels,
        cellHeightPixels,
        object : TerminalBackend.Sink {
            override fun onOutput(data: ByteArray, offset: Int, count: Int) = sink.onOutput(data, offset, count)
            override fun onReplay(data: ByteArray, offset: Int, count: Int) = sink.onReplay(data, offset, count)
            override fun onExit(status: Int?, reason: String?) = sink.onExit(status, reason)
        }
    )

    override fun write(data: ByteArray, offset: Int, count: Int) = this@forTermux.write(data, offset, count)
    override fun resize(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) = this@forTermux.resize(columns, rows, cellWidthPixels, cellHeightPixels)
    override fun close() = this@forTermux.close()
    override fun disconnect() = this@forTermux.disconnect()
}
