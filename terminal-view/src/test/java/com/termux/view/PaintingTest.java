// Written for pocketnix, not from upstream Termux: GPL-3.0-or-later.
package com.termux.view;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** When output reaches the screen, and how the cursor blinks, against a clock moved by hand. */
public class PaintingTest {

    private final FakeClock clock = new FakeClock(16);
    private int paints;
    private final FrameScheduler frames = new FrameScheduler(clock, () -> paints++);

    {
        frames.attach();
    }

    @Test
    public void manyChangesInAFrameGiveOnePaint() {
        for (int i = 0; i < 50; i++) frames.changed();
        clock.advance(100);
        assertEquals(1, paints);
    }

    @Test
    public void aRedrawInChunksPaintsOnceItPauses() {
        frames.changed();
        clock.advance(10);
        frames.changed();
        clock.advance(10);
        frames.changed();
        assertEquals("still arriving", 0, paints);
        clock.advance(40);
        assertEquals(1, paints);
    }

    @Test
    public void continuousOutputStillPaints() {
        for (int t = 0; t < 100; t += 5) {
            frames.changed();
            clock.advance(5);
        }
        assertTrue(paints + " paints", paints >= 3);
    }

    @Test
    public void nothingWakesWithNothingToDo() {
        clock.advance(1000);
        assertTrue(clock.nothingScheduled());
        assertEquals(0, clock.wakeUps);
        frames.changed();
        clock.advance(100);
        assertTrue("after its paint", clock.nothingScheduled());
    }

    @Test
    public void detachingLeavesNothingScheduledAndAttachingCatchesUp() {
        frames.changed();
        frames.detach();
        assertTrue(clock.nothingScheduled());
        frames.changed();
        assertTrue(clock.nothingScheduled());
        clock.advance(100);
        assertEquals(0, paints);
        frames.attach();
        clock.advance(100);
        assertEquals(1, paints);
    }

    private final class Blink implements CursorBlinker.Host {
        boolean enabled;
        boolean visible = true;
        int redraws;
        int toggles;

        @Override public void setCursorBlinking(boolean on) { enabled = on; }
        @Override public void setCursorBlinkState(boolean state) {
            if (state != visible) toggles++;
            visible = state;
        }
        @Override public void redraw() { redraws++; }
    }

    private final Blink blink = new Blink();
    private final CursorBlinker blinker = new CursorBlinker(clock, blink);

    @Test
    public void blinkTogglesAtTheRate() {
        blinker.start(500);
        assertTrue("enabling shows it at once", blink.visible);
        clock.advance(499);
        assertEquals(0, blink.toggles);
        clock.advance(1);
        assertFalse(blink.visible);
        clock.advance(500);
        assertTrue(blink.visible);
        assertEquals(2, blink.toggles);
    }

    @Test
    public void outputKeepsTheCursorSolidUntilAFullIntervalAfterItPauses() {
        blinker.start(500);
        for (int t = 0; t < 3000; t += 100) {
            blinker.activity();
            clock.advance(100);
        }
        assertEquals(0, blink.toggles);
        blinker.activity();
        clock.advance(499);
        assertEquals(0, blink.toggles);
        clock.advance(1);
        assertEquals(1, blink.toggles);
    }

    @Test
    public void outputShowsAHiddenCursorAtOnce() {
        blinker.start(500);
        clock.advance(500);
        assertFalse(blink.visible);
        blinker.activity();
        assertTrue(blink.visible);
    }

    @Test
    public void stoppingRestoresVisibilityAndWakesNothing() {
        blinker.start(500);
        clock.advance(500);
        assertFalse(blink.visible);
        blinker.stop();
        assertTrue(blink.visible);
        assertFalse(blink.enabled);
        assertTrue(clock.nothingScheduled());
    }

    @Test
    public void aPausedBlinkWakesNothingAndResumes() {
        blinker.start(500);
        blinker.pause();
        assertTrue(clock.nothingScheduled());
        clock.advance(5000);
        assertEquals(0, blink.toggles);
        blinker.resume();
        clock.advance(500);
        assertEquals(1, blink.toggles);
    }

    @Test
    public void aBlinkWakesOncePerInterval() {
        blinker.start(500);
        clock.advance(5000);
        assertEquals(10, clock.wakeUps);
        assertEquals(10, blink.toggles);
    }

    @Test
    public void theCellUnderAPoint() {
        // Font width 10, line spacing 20, ascent offset 15, scrolled to row -2 of 5 history rows on 80x24.
        assertArrayEquals(new int[] {2, -1}, CellLocator.cellAt(25, 35, 10, 20, 15, -2, 80, 24, 5));
        assertNull(CellLocator.cellAt(-1, 35, 10, 20, 15, -2, 80, 24, 5));
        assertNull("past the right", CellLocator.cellAt(805, 35, 10, 20, 15, -2, 80, 24, 5));
        assertNull("below the screen", CellLocator.cellAt(25, 15 + 20 * 26, 10, 20, 15, -2, 80, 24, 5));
        assertNull("past the history", CellLocator.cellAt(25, -100, 10, 20, 15, -2, 80, 24, 5));
    }

    @Test
    public void widthsAreBoundedAndForgetful() {
        CodePointWidths widths = new CodePointWidths();
        assertTrue(Float.isNaN(widths.get(0x4e00)));
        widths.put(0x4e00, 20f);
        assertEquals(20f, widths.get(0x4e00), 0f);
        for (int cp = 0x10000; cp < 0x20000; cp++) widths.put(cp, 1f);
        assertTrue(widths.size() + " entries", widths.size() < 4096);
    }
}
