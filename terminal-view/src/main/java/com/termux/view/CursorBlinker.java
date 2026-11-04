// Written for pocketnix, not from upstream Termux: GPL-3.0-or-later.
package com.termux.view;

/**
 * Blinks the cursor at a rate. Output and typing keep it solid, and blinking resumes a full interval after they pause,
 * as a block cursor inverts its cell, and a blink during typing reads as flicker. One delayed wake-up per interval, none
 * while off or paused.
 */
final class CursorBlinker {

    /** What the blink acts on: whichever emulator the view shows now. */
    interface Host {
        void setCursorBlinking(boolean enabled);

        void setCursorBlinkState(boolean visible);

        void redraw();
    }

    private final ViewClock mClock;
    private final Host mHost;
    private final Runnable mTick = this::onTick;

    private int mRateMs;
    private boolean mEnabled;
    private boolean mPaused;
    private boolean mVisible = true;
    private boolean mPosted;
    private long mNextToggle;

    CursorBlinker(ViewClock clock, Host host) {
        mClock = clock;
        mHost = host;
    }

    /** Starts blinking, with the cursor showing at once. */
    void start(int rateMs) {
        cancel();
        mRateMs = rateMs;
        mEnabled = true;
        mVisible = true;
        mHost.setCursorBlinking(true);
        mHost.setCursorBlinkState(true);
        mHost.redraw();
        mNextToggle = mClock.now() + mRateMs;
        postTick(mRateMs);
    }

    /** Stops blinking, with the cursor back as the program left it. */
    void stop() {
        cancel();
        if (!mEnabled) return;
        mEnabled = false;
        mVisible = true;
        mHost.setCursorBlinkState(true);
        mHost.setCursorBlinking(false);
        mHost.redraw();
    }

    /** Output or typing: solid for a full interval from now. */
    void activity() {
        if (!mEnabled) return;
        if (!mVisible) {
            mVisible = true;
            mHost.setCursorBlinkState(true);
            mHost.redraw();
        }
        mNextToggle = mClock.now() + mRateMs;
    }

    /** The view can't be seen, so nothing wakes for it. */
    void pause() {
        mPaused = true;
        cancel();
    }

    /** It can be seen again. */
    void resume() {
        mPaused = false;
        if (!mEnabled || mPosted) return;
        mNextToggle = mClock.now() + mRateMs;
        postTick(mRateMs);
    }

    private void cancel() {
        if (mPosted) {
            mClock.removeDelayed(mTick);
            mPosted = false;
        }
    }

    private void postTick(long delayMs) {
        if (mPaused) return;
        mPosted = true;
        mClock.postDelayed(mTick, delayMs);
    }

    private void onTick() {
        mPosted = false;
        if (!mEnabled) return;
        long now = mClock.now();
        if (now < mNextToggle) {
            postTick(mNextToggle - now);
            return;
        }
        mVisible = !mVisible;
        mHost.setCursorBlinkState(mVisible);
        mHost.redraw();
        mNextToggle = now + mRateMs;
        postTick(mRateMs);
    }
}
