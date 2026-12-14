// Modified by the pocketnix project, 2026-12-14: can be opened again after a close; keeps replayed bytes apart from live ones.
package com.termux.terminal;

import java.util.ArrayDeque;

/** A circular byte buffer allowing one producer and one consumer thread. */
final class ByteQueue {

    private final byte[] mBuffer;
    private int mHead;
    private int mStoredBytes;
    private boolean mOpen = true;

    /** Bytes ever written and ever read, and the replay's spans in that count, [start, end), oldest first. */
    private long mWritten;
    private long mTaken;
    private final ArrayDeque<long[]> mReplays = new ArrayDeque<>();
    private boolean mReplayed;

    public ByteQueue(int size) {
        mBuffer = new byte[size];
    }

    public synchronized void close() {
        mOpen = false;
        notify();
    }

    /** Opens it again, empty, after a {@link #close()}. */
    public synchronized void reopen() {
        mOpen = true;
        mHead = 0;
        mStoredBytes = 0;
        mTaken = mWritten;
        mReplays.clear();
    }

    /** Whether the bytes the last {@link #read} returned are replay, written as such: a read returns only one kind. */
    public synchronized boolean replayed() {
        return mReplayed;
    }

    public synchronized int read(byte[] buffer, boolean block) {
        while (mStoredBytes == 0 && mOpen) {
            if (block) {
                try {
                    wait();
                } catch (InterruptedException e) {
                    // Ignore.
                }
            } else {
                return 0;
            }
        }
        if (!mOpen) return -1;

        while (!mReplays.isEmpty() && mReplays.peekFirst()[1] <= mTaken) mReplays.pollFirst();
        long[] span = mReplays.peekFirst();
        mReplayed = span != null && span[0] <= mTaken;
        int length = buffer.length;
        if (span != null) length = (int) Math.min(length, (mReplayed ? span[1] : span[0]) - mTaken);

        int totalRead = 0;
        int bufferLength = mBuffer.length;
        boolean wasFull = bufferLength == mStoredBytes;
        int offset = 0;
        while (length > 0 && mStoredBytes > 0) {
            int oneRun = Math.min(bufferLength - mHead, mStoredBytes);
            int bytesToCopy = Math.min(length, oneRun);
            System.arraycopy(mBuffer, mHead, buffer, offset, bytesToCopy);
            mHead += bytesToCopy;
            if (mHead >= bufferLength) mHead = 0;
            mStoredBytes -= bytesToCopy;
            length -= bytesToCopy;
            offset += bytesToCopy;
            totalRead += bytesToCopy;
        }
        mTaken += totalRead;
        if (wasFull) notify();
        return totalRead;
    }

    /**
     * Attempt to write the specified portion of the provided buffer to the queue.
     * <p/>
     * Returns whether the output was totally written, false if it was closed before.
     */
    public boolean write(byte[] buffer, int offset, int lengthToWrite) {
        return write(buffer, offset, lengthToWrite, false);
    }

    /** As {@link #write(byte[], int, int)}, the bytes marked as replay if {@code replay}. */
    public boolean write(byte[] buffer, int offset, int lengthToWrite, boolean replay) {
        if (lengthToWrite + offset > buffer.length) {
            throw new IllegalArgumentException("length + offset > buffer.length");
        } else if (lengthToWrite <= 0) {
            throw new IllegalArgumentException("length <= 0");
        }

        final int bufferLength = mBuffer.length;

        synchronized (this) {
            while (lengthToWrite > 0) {
                while (bufferLength == mStoredBytes && mOpen) {
                    try {
                        wait();
                    } catch (InterruptedException e) {
                        // Ignore.
                    }
                }
                if (!mOpen) return false;
                final boolean wasEmpty = mStoredBytes == 0;
                int bytesToWriteBeforeWaiting = Math.min(lengthToWrite, bufferLength - mStoredBytes);
                lengthToWrite -= bytesToWriteBeforeWaiting;

                while (bytesToWriteBeforeWaiting > 0) {
                    int tail = mHead + mStoredBytes;
                    int oneRun;
                    if (tail >= bufferLength) {
                        // Buffer: [.............]
                        // ________________H_______T
                        // =>
                        // Buffer: [.............]
                        // ___________T____H
                        // onRun= _____----_
                        tail = tail - bufferLength;
                        oneRun = mHead - tail;
                    } else {
                        oneRun = bufferLength - tail;
                    }
                    int bytesToCopy = Math.min(oneRun, bytesToWriteBeforeWaiting);
                    System.arraycopy(buffer, offset, mBuffer, tail, bytesToCopy);
                    if (replay) {
                        long[] last = mReplays.peekLast();
                        if (last != null && last[1] == mWritten) last[1] += bytesToCopy;
                        else mReplays.addLast(new long[] {mWritten, mWritten + bytesToCopy});
                    }
                    mWritten += bytesToCopy;
                    offset += bytesToCopy;
                    bytesToWriteBeforeWaiting -= bytesToCopy;
                    mStoredBytes += bytesToCopy;
                }
                if (wasEmpty) notify();
            }
        }
        return true;
    }
}
