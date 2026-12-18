// Modified by the pocketnix project, 2026-12-18: only what a view needs of a session, an emulator and the way to its host, in place of a local subprocess.
package com.termux.terminal;

import java.nio.charset.StandardCharsets;

/**
 * A terminal session as a view sees it: the emulator, made at the first size, and the user's input. What carries the
 * session, and when its output reaches the emulator, is the {@link Host}'s. On the main thread.
 */
public final class TerminalSession {

    /** What carries the session. */
    public interface Host {
        /** Sends input; the bytes are the caller's again once this returns. */
        void write(byte[] data, int offset, int count);

        /** The terminal's size, after the first has made the emulator and before a later one resizes it. */
        void resize(int columns, int rows, int cellWidthPixels, int cellHeightPixels);
    }

    private static final String LOG_TAG = "TerminalSession";

    private final Host mHost;
    private final TerminalOutput mOutput;
    private final Integer mTranscriptRows;
    private final TerminalSessionClient mClient;

    private TerminalEmulator mEmulator;

    /** Buffer to write translate code points into utf8 before writing to the host. */
    private final byte[] mUtf8InputBuffer = new byte[5];

    /** @param output What the emulator's output causes: its answers, title, bell and the rest. */
    public TerminalSession(Host host, TerminalOutput output, Integer transcriptRows, TerminalSessionClient client) {
        mHost = host;
        mOutput = output;
        mTranscriptRows = transcriptRows;
        mClient = client;
    }

    /** Tells the host the new size and reflows or makes the emulator. */
    public void updateSize(int columns, int rows, int cellWidthPixels, int cellHeightPixels) {
        if (mEmulator == null) {
            mEmulator = new TerminalEmulator(mOutput, columns, rows, cellWidthPixels, cellHeightPixels, mTranscriptRows, mClient);
            mHost.resize(columns, rows, cellWidthPixels, cellHeightPixels);
        } else {
            mHost.resize(columns, rows, cellWidthPixels, cellHeightPixels);
            mEmulator.resize(columns, rows, cellWidthPixels, cellHeightPixels);
        }
    }

    /** The emulator; null before the first size. */
    public TerminalEmulator getEmulator() {
        return mEmulator;
    }

    public void write(String data) {
        if (data == null) return;
        byte[] bytes = data.getBytes(StandardCharsets.UTF_8);
        mHost.write(bytes, 0, bytes.length);
    }

    /** Write the Unicode code point to the terminal encoded in UTF-8. */
    public void writeCodePoint(boolean prependEscape, int codePoint) {
        if (codePoint < 0 || codePoint > 1114111 || (codePoint >= 0xD800 && codePoint <= 0xDFFF)) {
            // 1114111 (= 2**16 + 1024**2 - 1) is the highest code point, [0xD800,0xDFFF] is the surrogate range.
            Logger.logWarn(mClient, LOG_TAG, "Invalid code point: " + codePoint);
            return;
        }

        int bufferPosition = 0;
        if (prependEscape) mUtf8InputBuffer[bufferPosition++] = 27;

        if (codePoint <= /* 7 bits */0b1111111) {
            mUtf8InputBuffer[bufferPosition++] = (byte) codePoint;
        } else if (codePoint <= /* 11 bits */0b11111111111) {
            /* 110xxxxx leading byte with leading 5 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b11000000 | (codePoint >> 6));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | (codePoint & 0b111111));
        } else if (codePoint <= /* 16 bits */0b1111111111111111) {
            /* 1110xxxx leading byte with leading 4 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b11100000 | (codePoint >> 12));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | ((codePoint >> 6) & 0b111111));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | (codePoint & 0b111111));
        } else { /* We have checked codePoint <= 1114111 above, so we have max 21 bits = 0b111111111111111111111 */
            /* 11110xxx leading byte with leading 3 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b11110000 | (codePoint >> 18));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | ((codePoint >> 12) & 0b111111));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | ((codePoint >> 6) & 0b111111));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | (codePoint & 0b111111));
        }
        mHost.write(mUtf8InputBuffer, 0, bufferPosition);
    }

}
