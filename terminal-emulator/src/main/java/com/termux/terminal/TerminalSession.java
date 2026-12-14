// Modified by the pocketnix project, 2026-12-14: can continue after its end on another backend, without the earlier run's input, and answers, rings, notifies and touches the clipboard for nothing in a replay; 2026-11-04: runs over a TerminalBackend instead of a local subprocess, with bounded input, coalesced wake-ups and the DECSET 2026 hold; tells its client what taking output in cost.
package com.termux.terminal;

import android.annotation.SuppressLint;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.os.SystemClock;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A terminal session, consisting of a {@link TerminalBackend} coupled to a terminal interface.
 * <p>
 * When the size is made known by a call to {@link #updateSize(int, int, int, int)} terminal emulation will begin and
 * the backend starts. All terminal emulation and callback methods will be performed on the main thread.
 * <p>
 * The backend may be asked to end with the {@link #finishIfRunning()} method.
 * <p>
 * NOTE: The terminal session may outlive the EmulatorView, so be careful with callbacks!
 */
public final class TerminalSession extends TerminalOutput {

    private static final int MSG_DRAIN = 1;
    private static final int MSG_SYNC_TIMEOUT = 2;

    /** Input held for a backend that isn't reading: room for a large paste. Past it, input is dropped with a warning. */
    static final int MAX_PENDING_INPUT_BYTES = 8 * 1024 * 1024;

    /** How long a program may hold the screen (DECSET 2026) before it's shown anyway: it may have died mid-frame. */
    static final long SYNC_HOLD_TIMEOUT_MS = 1000;

    /** Reads taken after the end before giving up on a backend still writing: its contract says it won't. */
    private static final int MAX_READS_AFTER_EXIT = 64;

    /**
     * The most one message on the main thread takes in, as a few bytes of output can cost a screenful of work: what's between
     * two messages, as input, gets its turn. An app-not-responding kill powers off the VM.
     */
    static final int MAX_DRAIN_BYTES = 4 * 1024;

    // The last of each in a batch: each is a binder call a few bytes can ask for, and the later one replaces the earlier.
    private String mClipInBatch;
    private boolean mNotifyInBatch;
    private String mNotifyTitleInBatch;
    private String mNotifyBodyInBatch;

    public final String mHandle = UUID.randomUUID().toString();

    TerminalEmulator mEmulator;

    /**
     * A queue written to from the backend's threads when it outputs, and read by main thread to process by terminal
     * emulator.
     */
    final ByteQueue mProcessToTerminalIOQueue = new ByteQueue(64 * 1024);

    private final ArrayDeque<byte[]> mPendingInput = new ArrayDeque<>();
    private long mPendingInputBytes;
    private boolean mInputClosed;
    /** Which run's writer may take {@link #mPendingInput}: a resume starts the next, and an earlier writer still in a write stops. */
    private int mInputGeneration;
    private boolean mInputOverflowLogged;

    /** Buffer to write translate code points into utf8 before writing to the backend. */
    private final byte[] mUtf8InputBuffer = new byte[5];

    /** Callback which gets notified when a session finishes or changes title. */
    TerminalSessionClient mClient;

    private TerminalBackend mBackend;

    /** Set by the application for user identification of session, not by terminal. */
    public String mSessionName;

    final Handler mMainThreadHandler = new MainThreadHandler();

    private final Integer mTranscriptRows;

    private final byte[] mReceiveBuffer = new byte[MAX_DRAIN_BYTES];

    /** A drain message is on its way, so more output needs no other. */
    private final AtomicBoolean mDrainPosted = new AtomicBoolean();

    private final AtomicBoolean mExitReported = new AtomicBoolean();
    private volatile Integer mExitStatus;
    private volatile String mExitReason;
    private int mReadsAfterExit;

    /** Whether the session has ended, as told to the client. */
    private boolean mFinished;

    /** The emulator is taking in replayed output, on the main thread: what it writes back answers nothing live. */
    private boolean mReplaying;

    /** The emulator's way back to the backend, which a replay mutes; the user's input goes through {@link #write} alone. */
    private final TerminalOutput mEmulatorOutput = new EmulatorOutput();

    private int mLastColumns, mLastRows, mLastCellWidth, mLastCellHeight;

    /** The screen changed while a program held it. */
    private boolean mHeldChange;
    /** When the current hold stops being honoured, or 0 with none. */
    private long mHoldDeadline;

    /** Asks the main thread for a drain; whether that was queued. */
    interface DrainPoster {
        boolean post();
    }

    private volatile DrainPoster mDrainPoster = () -> mMainThreadHandler.sendEmptyMessage(MSG_DRAIN);
    private LongClock mClock = SystemClock::uptimeMillis;

    private static final String LOG_TAG = "TerminalSession";

    interface LongClock {
        long now();
    }

    public TerminalSession(TerminalBackend backend, Integer transcriptRows, TerminalSessionClient client) {
        this.mBackend = backend;
        this.mTranscriptRows = transcriptRows;
        this.mClient = client;
    }

    /**
     * @param client The {@link TerminalSessionClient} interface implementation to allow
     *               for communication between {@link TerminalSession} and its client.
     */
    public void updateTerminalSessionClient(TerminalSessionClient client) {
        mClient = client;

        if (mEmulator != null)
            mEmulator.updateTerminalSessionClient(client);
    }

    /** Inform the backend of the new size and reflow or initialize the emulator. */
    public void updateSize(int columns, int rows, int cellWidthPixels, int cellHeightPixels) {
        if (mEmulator == null) {
            initializeEmulator(columns, rows, cellWidthPixels, cellHeightPixels);
        } else {
            boolean changed = columns != mLastColumns || rows != mLastRows || cellWidthPixels != mLastCellWidth || cellHeightPixels != mLastCellHeight;
            remember(columns, rows, cellWidthPixels, cellHeightPixels);
            if (changed && isRunning()) {
                try {
                    mBackend.resize(columns, rows, cellWidthPixels, cellHeightPixels);
                } catch (RuntimeException e) {
                    Logger.logStackTraceWithMessage(mClient, LOG_TAG, "The backend's resize failed", e);
                }
            }
            mEmulator.resize(columns, rows, cellWidthPixels, cellHeightPixels);
        }
    }

    private void remember(int columns, int rows, int cellWidthPixels, int cellHeightPixels) {
        mLastColumns = columns;
        mLastRows = rows;
        mLastCellWidth = cellWidthPixels;
        mLastCellHeight = cellHeightPixels;
    }

    /** The terminal title as set through escape sequences or null if none set. */
    public String getTitle() {
        return (mEmulator == null) ? null : mEmulator.getTitle();
    }

    /**
     * Set the terminal emulator's window size and start terminal emulation.
     *
     * @param columns The number of columns in the terminal window.
     * @param rows    The number of rows in the terminal window.
     */
    public void initializeEmulator(int columns, int rows, int cellWidthPixels, int cellHeightPixels) {
        mEmulator = new TerminalEmulator(mEmulatorOutput, columns, rows, cellWidthPixels, cellHeightPixels, mTranscriptRows, mClient);
        remember(columns, rows, cellWidthPixels, cellHeightPixels);

        startInput(mBackend);

        try {
            mBackend.start(columns, rows, cellWidthPixels, cellHeightPixels, new BackendSink());
        } catch (RuntimeException e) {
            Logger.logStackTraceWithMessage(mClient, LOG_TAG, "The backend's start failed", e);
            new BackendSink().onExit(null, "The session didn't start: " + e.getMessage());
        }
    }

    /** What the backend calls, from any thread. */
    private final class BackendSink implements TerminalBackend.Sink {
        @Override
        public boolean onOutput(byte[] data, int offset, int count) {
            return queue(data, offset, count, false);
        }

        @Override
        public boolean onReplay(byte[] data, int offset, int count) {
            return queue(data, offset, count, true);
        }

        private boolean queue(byte[] data, int offset, int count, boolean replay) {
            if (mExitReported.get()) return false;
            if (count <= 0) return true;
            if (!mProcessToTerminalIOQueue.write(data, offset, count, replay)) return false;
            requestDrain();
            return true;
        }

        @Override
        public void onExit(Integer status, String reason) {
            if (!mExitReported.compareAndSet(false, true)) return;
            mExitStatus = status;
            mExitReason = reason;
            requestDrain();
        }
    }

    private void requestDrain() {
        if (mDrainPosted.compareAndSet(false, true) && !mDrainPoster.post())
            mDrainPosted.set(false);
    }

    private void startInput(TerminalBackend backend) {
        int generation;
        synchronized (mPendingInput) {
            generation = mInputGeneration;
        }
        Thread writer = new Thread(() -> pumpInput(backend, generation), "TermSessionOutputWriter[" + mHandle + "]");
        writer.setDaemon(true);
        writer.start();
    }

    /** Takes run {@code generation}'s input to its {@code backend} until the end, on its own thread as a backend's write may block. */
    private void pumpInput(TerminalBackend backend, int generation) {
        while (true) {
            byte[] chunk;
            synchronized (mPendingInput) {
                while (mPendingInput.isEmpty() && !mInputClosed && generation == mInputGeneration) {
                    try {
                        mPendingInput.wait();
                    } catch (InterruptedException e) {
                        // Ignore.
                    }
                }
                if (mInputClosed || generation != mInputGeneration) return;
                chunk = mPendingInput.poll();
                mPendingInputBytes -= chunk.length;
            }
            try {
                backend.write(chunk, 0, chunk.length);
            } catch (Throwable e) {
                // The session runs until the backend reports its end; what's typed until then has nowhere to go.
                Logger.logWarn(mClient, LOG_TAG, "The backend's write failed: " + e);
                synchronized (mPendingInput) {
                    if (generation == mInputGeneration) closeInput();
                }
                return;
            }
        }
    }

    private void closeInput() {
        synchronized (mPendingInput) {
            mInputClosed = true;
            mPendingInput.clear();
            mPendingInputBytes = 0;
            mPendingInput.notifyAll();
        }
    }

    /** Write data to the backend. Never waits on it, as this runs on the main thread. */
    @Override
    public void write(byte[] data, int offset, int count) {
        if (count <= 0) return;
        synchronized (mPendingInput) {
            if (mInputClosed) return;
            if (mPendingInputBytes + count > MAX_PENDING_INPUT_BYTES) {
                if (!mInputOverflowLogged) {
                    mInputOverflowLogged = true;
                    Logger.logWarn(mClient, LOG_TAG, "The backend isn't taking input: dropping it past " + MAX_PENDING_INPUT_BYTES + " bytes");
                }
                return;
            }
            mInputOverflowLogged = false;
            byte[] copy = new byte[count];
            System.arraycopy(data, offset, copy, 0, count);
            mPendingInput.add(copy);
            mPendingInputBytes += count;
            mPendingInput.notifyAll();
        }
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
        write(mUtf8InputBuffer, 0, bufferPosition);
    }

    public TerminalEmulator getEmulator() {
        return mEmulator;
    }

    /** Notify the {@link #mClient} that the screen has changed. */
    protected void notifyScreenUpdate() {
        mClient.onTextChanged(this);
    }

    /** Reset state for terminal emulator state. */
    public void reset() {
        mEmulator.reset();
        mHeldChange = false;
        mHoldDeadline = 0;
        notifyScreenUpdate();
    }

    /**
     * Continues a finished session on {@code backend}: its screen and scrollback stay, and the backend's output follows at the
     * size last known. False, doing nothing, for a session that never started or hasn't ended.
     */
    public boolean resume(TerminalBackend backend) {
        if (mEmulator == null || isRunning()) return false;
        mBackend = backend;
        mExitReported.set(false);
        mExitStatus = null;
        mExitReason = null;
        mReadsAfterExit = 0;
        mProcessToTerminalIOQueue.reopen();
        synchronized (mPendingInput) {
            // Input the ended run left unsent, a "press Enter" among it, isn't for this session.
            mInputGeneration++;
            mPendingInput.clear();
            mPendingInputBytes = 0;
            mInputClosed = false;
            mPendingInput.notifyAll();
        }
        synchronized (this) {
            mFinished = false;
        }
        startInput(mBackend);
        try {
            backend.start(mLastColumns, mLastRows, mLastCellWidth, mLastCellHeight, new BackendSink());
        } catch (RuntimeException e) {
            Logger.logStackTraceWithMessage(mClient, LOG_TAG, "The backend's start failed", e);
            new BackendSink().onExit(null, "The session didn't start: " + e.getMessage());
        }
        return true;
    }

    /** Ask the backend to end this session, which goes on until it reports that it has. */
    public void finishIfRunning() {
        if (isRunning()) {
            try {
                mBackend.close();
            } catch (RuntimeException e) {
                Logger.logStackTraceWithMessage(mClient, LOG_TAG, "The backend's close failed", e);
            }
        }
    }

    /** The guest's streams are ending under this session: as {@link #finishIfRunning()}, for a backend that tells them apart. */
    public void disconnect() {
        if (isRunning()) {
            try {
                mBackend.disconnect();
            } catch (RuntimeException e) {
                Logger.logStackTraceWithMessage(mClient, LOG_TAG, "The backend's disconnect failed", e);
            }
        }
    }

    @Override
    public void titleChanged(String oldTitle, String newTitle) {
        mClient.onTitleChanged(this);
    }

    public synchronized boolean isRunning() {
        return !mFinished;
    }

    /** Only valid if not {@link #isRunning()}. The exit code or minus the signal, or null if unknown. */
    public Integer getExitStatus() {
        return mExitStatus;
    }

    @Override
    public void onCopyTextToClipboard(String text) {
        mClipInBatch = text;
    }

    @Override
    public void onPasteTextFromClipboard() {
        mClient.onPasteTextFromClipboard(this);
    }

    @Override
    public void onBell() {
        mClient.onBell(this);
    }

    @Override
    public void onColorsChanged() {
        mClient.onColorsChanged(this);
    }

    @Override
    public void onNotify(String title, String body) {
        mNotifyInBatch = true;
        mNotifyTitleInBatch = title;
        mNotifyBodyInBatch = body;
    }

    private void deliverBatch() {
        String clip = mClipInBatch;
        mClipInBatch = null;
        if (clip != null) mClient.onCopyTextToClipboard(this, clip);
        if (mNotifyInBatch) {
            mNotifyInBatch = false;
            mClient.onNotify(this, mNotifyTitleInBatch, mNotifyBodyInBatch);
        }
    }

    /**
     * Runs on this thread what the main thread's handler would, until nothing is left for it to do: all output
     * delivered so far, and the end if it was reported. For a thread that stands in for the main thread.
     */
    public void drainOutput() {
        mDrainPosted.set(false);
        expireHold();
        while (drainOnce()) {
            mDrainPosted.set(false);
        }
    }

    void setClockForTest(LongClock clock) {
        mClock = clock;
    }

    void setDrainPosterForTest(DrainPoster poster) {
        mDrainPoster = poster;
    }

    /** Takes one buffer of output in, and the end once output is done; whether there may be more. */
    private boolean drainOnce() {
        if (mFinished) return false;
        // Looked at before the read, an end means an empty read took all output delivered before it; looked at after, the empty read can predate both.
        boolean exited = mExitReported.get();
        int read = mProcessToTerminalIOQueue.read(mReceiveBuffer, false);
        if (read > 0) {
            long start = System.nanoTime();
            mReplaying = mProcessToTerminalIOQueue.replayed();
            try {
                feed(mReceiveBuffer, read);
            } finally {
                mReplaying = false;
            }
            mClient.onOutputTaken(read, start, System.nanoTime());
            deliverBatch();
            screenMaybeChanged();
        }
        if (exited && (read <= 0 || ++mReadsAfterExit >= MAX_READS_AFTER_EXIT)) {
            finish();
            return false;
        }
        return read > 0;
    }

    private void feed(byte[] bytes, int count) {
        try {
            mEmulator.append(bytes, count);
        } catch (Throwable t) {
            // A guest chose these bytes, and an app crash powers its VM off: the batch is what's lost.
            Logger.logStackTraceWithMessage(mClient, LOG_TAG, "The emulator failed on a batch of output", t);
            mEmulator.abortSequence();
        }
    }

    /** Tells the client of output just taken in, unless a program holds the screen for a frame it hasn't finished. */
    private void screenMaybeChanged() {
        boolean released = mEmulator.takeSynchronizedOutputRelease();
        if (mEmulator.isSynchronizedOutput()) {
            mHeldChange = true;
            // One frame ended and the next began in a chunk: that's a new hold, with its own time.
            if (mHoldDeadline == 0 || released) {
                mHoldDeadline = mClock.now() + SYNC_HOLD_TIMEOUT_MS;
                mMainThreadHandler.removeMessages(MSG_SYNC_TIMEOUT);
                mMainThreadHandler.sendEmptyMessageDelayed(MSG_SYNC_TIMEOUT, SYNC_HOLD_TIMEOUT_MS);
            }
            if (!released) return;
        } else {
            mHoldDeadline = 0;
            mMainThreadHandler.removeMessages(MSG_SYNC_TIMEOUT);
        }
        mHeldChange = false;
        notifyScreenUpdate();
    }

    private void expireHold() {
        if (mHoldDeadline == 0 || mClock.now() < mHoldDeadline || mEmulator == null) return;
        mHoldDeadline = 0;
        mEmulator.endSynchronizedOutput();
        mEmulator.takeSynchronizedOutputRelease();
        if (mHeldChange) {
            mHeldChange = false;
            notifyScreenUpdate();
        }
    }

    /** Tells the end: everything the backend delivered is on screen by now. */
    private void finish() {
        synchronized (this) {
            mFinished = true;
        }
        mProcessToTerminalIOQueue.close();
        closeInput();
        mMainThreadHandler.removeMessages(MSG_SYNC_TIMEOUT);
        try {
            mBackend.close();
        } catch (RuntimeException e) {
            Logger.logStackTraceWithMessage(mClient, LOG_TAG, "The backend's close failed", e);
        }

        // Output can have stopped inside a sequence, which would swallow this.
        mEmulator.abortSequence();
        mEmulator.endSynchronizedOutput();
        mEmulator.takeSynchronizedOutputRelease();
        mHoldDeadline = 0;
        mHeldChange = false;
        byte[] bytesToWrite = ("\r\n[" + describeExit() + " - press Enter]").getBytes(StandardCharsets.UTF_8);
        feed(bytesToWrite, bytesToWrite.length);
        notifyScreenUpdate();

        mClient.onSessionFinished(this);
    }

    private String describeExit() {
        if (mExitReason != null) return mExitReason;
        Integer status = mExitStatus;
        if (status != null && status > 0) return "Process completed (code " + status + ")";
        if (status != null && status < 0) return "Process completed (signal " + (-status) + ")";
        return "Process completed";
    }

    /** The session as its emulator sees it: the same, but for writes, bells, notifications and clipboard use while it takes in a replay. */
    private final class EmulatorOutput extends TerminalOutput {
        @Override
        public void write(byte[] data, int offset, int count) {
            if (!mReplaying) TerminalSession.this.write(data, offset, count);
        }

        @Override
        public void titleChanged(String oldTitle, String newTitle) {
            TerminalSession.this.titleChanged(oldTitle, newTitle);
        }

        @Override
        public void onCopyTextToClipboard(String text) {
            if (!mReplaying) TerminalSession.this.onCopyTextToClipboard(text);
        }

        @Override
        public void onPasteTextFromClipboard() {
            if (!mReplaying) TerminalSession.this.onPasteTextFromClipboard();
        }

        @Override
        public void onBell() {
            if (!mReplaying) TerminalSession.this.onBell();
        }

        @Override
        public void onColorsChanged() {
            TerminalSession.this.onColorsChanged();
        }

        @Override
        public void onNotify(String title, String body) {
            if (!mReplaying) TerminalSession.this.onNotify(title, body);
        }
    }

    @SuppressLint("HandlerLeak")
    class MainThreadHandler extends Handler {

        MainThreadHandler() {
            // Not the creating thread's: a model can be built on a thread with no looper.
            super(Looper.getMainLooper());
        }

        @Override
        public void handleMessage(Message msg) {
            if (msg.what == MSG_SYNC_TIMEOUT) {
                try {
                    expireHold();
                } catch (Throwable t) {
                    Logger.logStackTraceWithMessage(mClient, LOG_TAG, "Ending a hold failed", t);
                }
                return;
            }
            mDrainPosted.set(false);
            try {
                expireHold();
                if (drainOnce()) requestDrain();
            } catch (Throwable t) {
                // A client's callback, on the main thread, where a crash powers the VM off.
                Logger.logStackTraceWithMessage(mClient, LOG_TAG, "Taking in output failed", t);
                // A backend blocked on the full queue sends no other wake-up. Each drain takes a buffer, so this ends.
                requestDrain();
            }
        }

    }

}
