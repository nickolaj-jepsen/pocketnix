// Written for pocketnix, not from upstream Termux: GPL-3.0-or-later.
package com.termux.view;

/** Time and wake-ups for what paints, which a JVM test drives by hand. */
interface ViewClock {
    /** Milliseconds, from any fixed point. */
    long now();

    /** Runs {@code callback} once at the next display frame. */
    void postFrame(Runnable callback);

    void removeFrame(Runnable callback);

    /** Runs {@code callback} once after {@code delayMs}. */
    void postDelayed(Runnable callback, long delayMs);

    void removeDelayed(Runnable callback);
}
