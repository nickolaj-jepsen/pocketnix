// Written for pocketnix, not from upstream Termux: GPL-3.0-or-later.
package com.termux.terminal;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** What a view gets from a session. */
public class TerminalSessionTest extends TerminalTestCase {

    private final List<String> sizes = new ArrayList<>();
    private final ByteArrayOutputStream written = new ByteArrayOutputStream();
    private TerminalSession session;

    private final TerminalSession.Host host = new TerminalSession.Host() {
        @Override public void write(byte[] data, int offset, int count) { written.write(data, offset, count); }

        @Override public void resize(int columns, int rows, int w, int h) {
            TerminalEmulator e = session.getEmulator();
            sizes.add(columns + "x" + rows + " with " + (e == null ? "none" : e.mColumns + "x" + e.mRows));
        }
    };

    @Override protected void setUp() throws Exception {
        super.setUp();
        session = new TerminalSession(host, new MockTerminalOutput(), 100, null);
    }

    private String typed() {
        return new String(written.toByteArray(), StandardCharsets.UTF_8);
    }

    public void testTheFirstSizeMakesTheEmulatorBeforeTheHostHearsOfIt() {
        assertNull(session.getEmulator());
        session.updateSize(10, 3, 10, 20);
        session.updateSize(20, 5, 10, 20);
        assertEquals(Arrays.asList("10x3 with 10x3", "20x5 with 10x3"), sizes);
        assertEquals(20, session.getEmulator().mColumns);
    }

    public void testACodePointIsTypedAsUtf8BehindItsEscape() {
        for (int c : new int[] {'a', 0xe9, 0x6f22, 0x1f600}) session.writeCodePoint(false, c);
        session.writeCodePoint(true, 'b');
        assertEquals("a\u00e9\u6f22\ud83d\ude00\033b", typed());
    }

    public void testAnInvalidCodePointTypesNothing() {
        session.writeCodePoint(false, 0xD800);
        session.writeCodePoint(false, 0x110000);
        session.writeCodePoint(false, -1);
        assertEquals("", typed());
    }
}
