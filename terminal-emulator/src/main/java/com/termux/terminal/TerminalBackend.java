// Written for pocketnix, not from upstream Termux: GPL-3.0-or-later.
package com.termux.terminal;

import java.io.IOException;

/**
 * Where a {@link TerminalSession}'s bytes come from and go to, in place of a local subprocess.
 * The app's `TerminalBackend` in `feature-terminal` states the contract, threads included.
 */
public interface TerminalBackend {

    /** Starts the session at its first known size; output and the end arrive through {@code sink}, from any thread. */
    void start(int columns, int rows, int cellWidthPixels, int cellHeightPixels, Sink sink);

    /** Sends terminal input, on the session's writer thread; it may block. */
    void write(byte[] data, int offset, int count) throws IOException;

    /** The size changed, on the main thread; it must not block. */
    void resize(int columns, int rows, int cellWidthPixels, int cellHeightPixels);

    /** Ends the session, idempotently; a running backend still reports {@link Sink#onExit}. */
    void close();

    /** The guest's streams are ending under the session: as {@link #close()} unless a backend tells the two apart. */
    default void disconnect() {
        close();
    }

    interface Sink {
        /** Output to show. Blocks while the terminal is behind; false once the session is gone. */
        boolean onOutput(byte[] data, int offset, int count);

        /**
         * Output the program made before, delivered ahead of any live output: it changes the screen, title and colours as
         * {@link #onOutput} does, but the emulator sends no answer to it, and rings, notifies and touches the clipboard for none of it.
         */
        default boolean onReplay(byte[] data, int offset, int count) {
            return onOutput(data, offset, count);
        }

        /** The session ended: the exit code or minus the signal, or null; {@code reason}, if any, is shown instead. */
        void onExit(Integer status, String reason);
    }
}
