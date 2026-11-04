// Written for pocketnix, not from upstream Termux: GPL-3.0-or-later.
package com.termux.view;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Time by hand, with display frames {@code frameMs} apart. */
final class FakeClock implements ViewClock {
    private static final class Delayed {
        final Runnable callback;
        final long at;

        Delayed(Runnable callback, long at) {
            this.callback = callback;
            this.at = at;
        }
    }

    private final long frameMs;
    private long now;
    private final List<Runnable> frames = new ArrayList<>();
    private final List<Delayed> delayed = new ArrayList<>();
    int wakeUps;

    FakeClock(long frameMs) {
        this.frameMs = frameMs;
    }

    @Override public long now() { return now; }
    @Override public void postFrame(Runnable callback) { frames.add(callback); }
    @Override public void removeFrame(Runnable callback) { frames.remove(callback); }
    @Override public void postDelayed(Runnable callback, long delayMs) { delayed.add(new Delayed(callback, now + delayMs)); }
    @Override public void removeDelayed(Runnable callback) { delayed.removeIf(d -> d.callback == callback); }

    boolean nothingScheduled() {
        return frames.isEmpty() && delayed.isEmpty();
    }

    /** Moves time on by {@code ms}, running what comes due, frames on their boundaries. */
    void advance(long ms) {
        long end = now + ms;
        while (true) {
            long nextFrame = frames.isEmpty() ? Long.MAX_VALUE : (now / frameMs + 1) * frameMs;
            Delayed next = delayed.stream().min(Comparator.comparingLong(d -> d.at)).orElse(null);
            long nextDelayed = next == null ? Long.MAX_VALUE : next.at;
            long due = Math.min(nextFrame, nextDelayed);
            if (due > end) break;
            now = Math.max(now, due);
            wakeUps++;
            if (nextDelayed <= nextFrame) {
                delayed.remove(next);
                next.callback.run();
            } else {
                List<Runnable> run = new ArrayList<>(frames);
                frames.clear();
                run.forEach(Runnable::run);
            }
        }
        now = end;
    }
}
