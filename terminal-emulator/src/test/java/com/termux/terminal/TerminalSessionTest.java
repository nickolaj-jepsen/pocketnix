// Written for pocketnix, not from upstream Termux: GPL-3.0-or-later.
package com.termux.terminal;

import junit.framework.TestCase;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** The session's side of a backend: what the app's contract test can't see of the library. */
public class TerminalSessionTest extends TestCase {

    private static final class Client implements TerminalSessionClient {
        int textChanges;
        int finished;
        final java.util.List<String> copied = new java.util.ArrayList<>();
        final java.util.List<String> notified = new java.util.ArrayList<>();

        @Override public void onTextChanged(TerminalSession s) { textChanges++; }
        @Override public void onTitleChanged(TerminalSession s) {}
        @Override public void onSessionFinished(TerminalSession s) { finished++; }
        @Override public void onCopyTextToClipboard(TerminalSession s, String text) { copied.add(text); }
        @Override public void onNotify(TerminalSession s, String title, String body) { notified.add(body); }
        @Override public void onBell(TerminalSession s) {}
        @Override public void onColorsChanged(TerminalSession s) {}
        @Override public void onTerminalCursorStateChange(boolean state) {}
        @Override public Integer getTerminalCursorStyle() { return null; }
        @Override public void logError(String tag, String message) {}
        @Override public void logWarn(String tag, String message) {}
        @Override public void logInfo(String tag, String message) {}
        @Override public void logDebug(String tag, String message) {}
        @Override public void logVerbose(String tag, String message) {}
        @Override public void logStackTraceWithMessage(String tag, String message, Exception e) {}
        @Override public void logStackTrace(String tag, Exception e) {}
    }

    private static class Backend implements TerminalBackend {
        Sink sink;
        final ByteArrayOutputStream written = new ByteArrayOutputStream();
        volatile CountDownLatch blockWrites;

        @Override public void start(int columns, int rows, int w, int h, Sink sink) { this.sink = sink; }
        @Override public void write(byte[] data, int offset, int count) throws IOException {
            CountDownLatch block = blockWrites;
            if (block != null) {
                try {
                    block.await();
                } catch (InterruptedException e) {
                    throw new IOException(e);
                }
            }
            synchronized (written) { written.write(data, offset, count); }
        }
        @Override public void resize(int columns, int rows, int w, int h) {}
        @Override public void close() {}

        void out(String text) {
            byte[] b = text.getBytes(StandardCharsets.UTF_8);
            sink.onOutput(b, 0, b.length);
        }
    }

    private final Client client = new Client();
    private final Backend backend = new Backend();
    private final TerminalSession session = new TerminalSession(backend, 100, client);

    private void started() {
        session.updateSize(10, 3, 10, 20);
    }

    public void testAHeldFrameTellsNothingUntilReleasedOnce() {
        started();
        backend.out("\033[?2026h");
        session.drainOutput();
        backend.out("a");
        session.drainOutput();
        assertEquals(0, client.textChanges);
        assertEquals("a", session.getEmulator().getScreen().getTranscriptText());
        backend.out("\033[?2026l");
        session.drainOutput();
        assertEquals(1, client.textChanges);
    }

    public void testRisReleasesAHold() {
        started();
        backend.out("\033[?2026ha");
        session.drainOutput();
        backend.out("\033c");
        session.drainOutput();
        assertEquals(1, client.textChanges);
        backend.out("b");
        session.drainOutput();
        assertEquals(2, client.textChanges);
    }

    public void testAHoldThatNeverEndsTimesOut() {
        long[] now = {1000};
        session.setClockForTest(() -> now[0]);
        started();
        backend.out("\033[?2026ha");
        session.drainOutput();
        assertEquals(0, client.textChanges);
        now[0] += TerminalSession.SYNC_HOLD_TIMEOUT_MS - 1;
        session.drainOutput();
        assertEquals(0, client.textChanges);
        now[0] += 1;
        session.drainOutput();
        assertEquals(1, client.textChanges);
        assertFalse(session.getEmulator().isSynchronizedOutput());
    }

    public void testABurstOfOutputPostsOneDrainUntilItsTaken() {
        int[] posts = {0};
        session.setDrainPosterForTest(() -> {
            posts[0]++;
            return true;
        });
        started();
        for (int i = 0; i < 5; i++) backend.out("a");
        assertEquals(1, posts[0]);
        session.drainOutput();
        backend.out("a");
        assertEquals(2, posts[0]);
    }

    public void testOneMessageTakesInABoundedAmount() throws Exception {
        session.setDrainPosterForTest(() -> true);
        started();
        byte[] output = new byte[3 * TerminalSession.MAX_DRAIN_BYTES];
        java.util.Arrays.fill(output, (byte) 'a');
        backend.sink.onOutput(output, 0, output.length);
        session.mMainThreadHandler.handleMessage(new android.os.Message());
        byte[] rest = new byte[output.length];
        assertEquals(output.length - TerminalSession.MAX_DRAIN_BYTES, session.mProcessToTerminalIOQueue.read(rest, false));
    }

    public void testABatchMakesOneClipboardWriteAndOneNotification() {
        started();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 20; i++) sb.append("\033]52;c;QQ==\007\033]9;first\007");
        sb.append("\033]52;c;Qg==\007\033]9;last\007");
        backend.out(sb.toString());
        session.drainOutput();
        assertEquals(java.util.Collections.singletonList("B"), client.copied);
        assertEquals(java.util.Collections.singletonList("last"), client.notified);
    }

    public void testTheEndReleasesAHoldBeforeItsTold() {
        started();
        backend.out("\033[?2026ha");
        session.drainOutput();
        backend.sink.onExit(0, null);
        session.drainOutput();
        assertEquals(1, client.finished);
        assertTrue(client.textChanges > 0);
    }

    public void testABackendThatDoesntReadCantFreezeWrites() throws Exception {
        backend.blockWrites = new CountDownLatch(1);
        started();
        byte[] paste = new byte[1024 * 1024];
        long before = System.nanoTime();
        for (int i = 0; i < 4; i++) session.write(paste, 0, paste.length);
        long tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - before);
        assertTrue("took " + tookMs + " ms", tookMs < 2000);
        backend.blockWrites.countDown();
        backend.sink.onExit(0, null);
        session.drainOutput();
    }

    public void testInputPastTheBoundIsDroppedNotQueued() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        backend.blockWrites = release;
        started();
        byte[] chunk = new byte[1024 * 1024];
        int writes = TerminalSession.MAX_PENDING_INPUT_BYTES / chunk.length + 8;
        for (int i = 0; i < writes; i++) session.write(chunk, 0, chunk.length);
        release.countDown();
        long deadline = System.currentTimeMillis() + 10_000;
        int total = TerminalSession.MAX_PENDING_INPUT_BYTES + chunk.length;
        int last = -1;
        while (System.currentTimeMillis() < deadline) {
            int size;
            synchronized (backend.written) { size = backend.written.size(); }
            if (size == last && size > 0) break;
            last = size;
            Thread.sleep(100);
        }
        assertTrue("took " + last, last <= total);
        assertTrue("took " + last, last >= TerminalSession.MAX_PENDING_INPUT_BYTES / 2);
        backend.sink.onExit(0, null);
        session.drainOutput();
    }

    public void testAWriteOfNothingIsNothing() {
        started();
        session.write(new byte[0], 0, 0);
        backend.sink.onExit(0, null);
        session.drainOutput();
    }

    public void testAnInvalidCodePointDoesntThrow() {
        started();
        session.writeCodePoint(false, 0xD800);
        session.writeCodePoint(false, 0x110000);
        session.writeCodePoint(false, -1);
        backend.sink.onExit(0, null);
        session.drainOutput();
    }

    public void testABackendThatThrowsOnStartEndsTheSession() {
        TerminalSession s = new TerminalSession(new Backend() {
            @Override public void start(int columns, int rows, int w, int h, Sink sink) {
                throw new IllegalStateException("no such thing");
            }
        }, 100, client);
        s.updateSize(40, 5, 10, 20);
        s.drainOutput();
        assertFalse(s.isRunning());
        assertTrue(s.getEmulator().getScreen().getTranscriptText().contains("no such thing"));
    }

    public void testACellSizeChangeAloneIsAResize() {
        int[] resizes = {0};
        TerminalSession s = new TerminalSession(new Backend() {
            @Override public void resize(int columns, int rows, int w, int h) { resizes[0]++; }
        }, 100, client);
        s.updateSize(10, 3, 10, 20);
        s.updateSize(10, 3, 10, 20);
        assertEquals(0, resizes[0]);
        s.updateSize(10, 3, 11, 22);
        assertEquals(1, resizes[0]);
    }
}
