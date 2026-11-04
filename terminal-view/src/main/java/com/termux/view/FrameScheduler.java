// Written for pocketnix, not from upstream Termux: GPL-3.0-or-later.
package com.termux.view;

/**
 * Decides when output reaches the screen. At most one paint per display frame, however much output arrives; a redraw
 * arriving in several chunks doesn't show its intermediate states, as a paint waits for output to pause for around a
 * frame; and continuous output still paints at {@link #MAX_HOLD_MS}. Between bursts it schedules nothing.
 */
final class FrameScheduler {

    /** How long output has to pause for: a 60 Hz frame, or two at 120 Hz. */
    static final long QUIET_MS = 16;

    /** The longest output can hold a paint off. */
    static final long MAX_HOLD_MS = 24;

    private final ViewClock mClock;
    private final Runnable mPaint;
    private final Runnable mOnFrame = this::onFrame;

    private boolean mDirty;
    private boolean mFramePosted;
    private boolean mAttached;
    private long mFirstChange;
    private long mLastChange;

    FrameScheduler(ViewClock clock, Runnable paint) {
        mClock = clock;
        mPaint = paint;
    }

    /** The screen changed. */
    void changed() {
        long now = mClock.now();
        if (!mDirty) {
            mDirty = true;
            mFirstChange = now;
        }
        mLastChange = now;
        post();
    }

    /** The view can paint: what changed meanwhile comes through. */
    void attach() {
        mAttached = true;
        if (mDirty) post();
    }

    /** The view can't paint, so nothing stays scheduled. Changes wait for {@link #attach()}. */
    void detach() {
        mAttached = false;
        if (mFramePosted) {
            mClock.removeFrame(mOnFrame);
            mFramePosted = false;
        }
    }

    private void post() {
        if (mAttached && !mFramePosted) {
            mFramePosted = true;
            mClock.postFrame(mOnFrame);
        }
    }

    private void onFrame() {
        mFramePosted = false;
        if (!mDirty) return;
        long now = mClock.now();
        if (now - mLastChange >= QUIET_MS || now - mFirstChange >= MAX_HOLD_MS) {
            mDirty = false;
            mPaint.run();
        } else {
            post();
        }
    }
}
