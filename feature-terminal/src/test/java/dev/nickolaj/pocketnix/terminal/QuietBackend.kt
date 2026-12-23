package dev.nickolaj.pocketnix.terminal

/** A stream that says only what a test tells its [sink]. */
internal class QuietBackend : TerminalBackend {
    lateinit var sink: TerminalBackend.Sink

    override fun start(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int, sink: TerminalBackend.Sink) {
        this.sink = sink
    }

    override fun write(data: ByteArray, offset: Int, count: Int) = Unit
    override fun resize(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) = Unit
    override fun close() = Unit
}
