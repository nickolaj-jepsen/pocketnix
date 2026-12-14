package dev.nickolaj.pocketnix.terminal

import java.io.IOException

/**
 * Where a [TerminalModel]'s bytes come from and go to: a PTY stream to a guest
 * agent, a VM console, or a test double.
 */
interface TerminalBackend {
    /**
     * Starts the session at its first known size. From then on the backend
     * delivers output through [sink], from any thread, and calls [Sink.onExit]
     * exactly once when the session ends (including when it fails to start).
     */
    fun start(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int, sink: Sink)

    /** Sends terminal input. Called on the model's writer thread; may block. */
    @Throws(IOException::class)
    fun write(data: ByteArray, offset: Int, count: Int)

    /** The terminal's size changed. Called on the main thread; must not block. */
    fun resize(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int)

    /** Ends the session, idempotently; a running backend still reports [Sink.onExit]. */
    fun close()

    /** The guest's streams are ending under the session: as [close], for a backend that can't tell a hang-up from a lost link. */
    fun disconnect() = close()

    /** Its tab is closed, after [close]: a session that outlived the backend's end, kept for a reattach, ends too. */
    fun discard() {}

    companion object {
        /** A full reset (RIS) and the scrollback's erasure (ED 3), which both engines take. */
        internal val START_OVER = "\u001bc\u001b[3J".toByteArray()
    }

    interface Sink {
        /** Output to show. Blocks while the terminal is behind; false once the session is gone. */
        fun onOutput(data: ByteArray, offset: Int, count: Int): Boolean

        /**
         * Output the session wrote before this backend attached, sent again ahead of the live output: shown as [onOutput]'s
         * is, but nothing the terminal answers to it reaches the session, whose program asked long ago.
         */
        fun onReplay(data: ByteArray, offset: Int, count: Int): Boolean = onOutput(data, offset, count)

        /**
         * The output that follows doesn't continue what came before (a replay past bytes the agent dropped): the terminal
         * starts over, scrollback included, before it. False once the session is gone.
         */
        fun onGap(): Boolean = onOutput(START_OVER, 0, START_OVER.size)

        /**
         * The session ended. [status] is the exit code, minus the signal number
         * that killed it, or null if unknown; [reason] is shown instead of a
         * status when not null.
         */
        fun onExit(status: Int?, reason: String?)
    }
}
