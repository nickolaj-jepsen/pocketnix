// Written for pocketnix, not from upstream Termux: GPL-3.0-or-later.
package com.termux.view;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.graphics.Canvas;
import android.graphics.Paint;

import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalOutput;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

/** What the renderer asks of a Canvas and Paint, recorded, as android.jar's do nothing on the JVM. */
public class RenderingTest {

    private static final class RecordingPaint extends Paint {
        boolean bold, underline, strike;
        float skew;
        int measures;
        String features;

        @Override public void setFontFeatureSettings(String settings) { features = settings; }
        @Override public void setFakeBoldText(boolean b) { bold = b; }
        @Override public void setUnderlineText(boolean b) { underline = b; }
        @Override public void setStrikeThruText(boolean b) { strike = b; }
        @Override public void setTextSkewX(float s) { skew = s; }
        @Override public float getFontSpacing() { return 20; }
        @Override public float ascent() { return -5; }
        @Override public float measureText(String text) { return 10; }
        @Override public float measureText(CharSequence text, int start, int end) { return 10; }
        @Override public float measureText(char[] text, int index, int count) {
            measures++;
            return 10;
        }
    }

    private static final class Run {
        final String text;
        final boolean bold, underline, strike, italic;

        Run(String text, RecordingPaint p) {
            this.text = text;
            bold = p.bold;
            underline = p.underline;
            strike = p.strike;
            italic = p.skew != 0;
        }
    }

    private final RecordingPaint paint = new RecordingPaint();
    private final List<Run> runs = new ArrayList<>();
    private final Canvas canvas = new Canvas() {
        @Override
        public void drawTextRun(char[] text, int index, int count, int contextIndex, int contextCount, float x, float y, boolean isRtl, Paint p) {
            runs.add(new Run(new String(text, index, count), (RecordingPaint) p));
        }
    };

    private final TerminalRenderer renderer = new TerminalRenderer(12, null, paint);
    private final TerminalEmulator emulator = new TerminalEmulator(new TerminalOutput() {
        @Override public void write(byte[] data, int offset, int count) {}
        @Override public void titleChanged(String oldTitle, String newTitle) {}
        @Override public void onCopyTextToClipboard(String text) {}
        @Override public void onPasteTextFromClipboard() {}
        @Override public void onBell() {}
        @Override public void onColorsChanged() {}
    }, 20, 2, 10, 20, 100, null);

    private void feed(String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        emulator.append(bytes, bytes.length);
    }

    private void render() {
        runs.clear();
        renderer.render(emulator, canvas, 0, -1, -1, -1, -1);
    }

    private Run runWith(String text) {
        for (Run r : runs) if (r.text.contains(text)) return r;
        throw new AssertionError("no run with " + text);
    }

    @Test
    public void ligaturesAreAskedFor() {
        assertTrue(paint.features, paint.features.contains("'liga' on"));
        assertTrue(paint.features, paint.features.contains("'calt' on"));
    }

    @Test
    public void noStyleLeaksIntoAPlainRun() {
        feed("\033[1;3;4;9mstyled\033[0mplain");
        render();
        Run styled = runWith("styled");
        assertTrue(styled.bold && styled.underline && styled.strike && styled.italic);
        Run plain = runWith("plain");
        assertFalse(plain.bold || plain.underline || plain.strike || plain.italic);
    }

    @Test
    public void noStyleLeaksIntoTheNextFrame() {
        feed("\033[1;3;4;9mstyled");
        render();
        feed("\033[2J\033[H\033[0mplain");
        render();
        Run plain = runWith("plain");
        assertFalse(plain.bold || plain.underline || plain.strike || plain.italic);
    }

    @Test
    public void aLinkIsUnderlinedWhateverSgrSays() {
        feed("\033]8;;https://a.example\033\\link\033[24mstill\033]8;;\033\\plain");
        render();
        assertTrue(runWith("link").underline);
        assertFalse(runWith("plain").underline);
    }

    @Test
    public void aNonAsciiCodePointIsMeasuredOncePerFont() {
        feed("éééèè");
        int before = paint.measures;
        render();
        render();
        assertEquals("one measure for each distinct code point, over both frames", 2, paint.measures - before);
    }
}
