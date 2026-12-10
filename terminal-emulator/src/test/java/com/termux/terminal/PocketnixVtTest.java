// Written for pocketnix, not from upstream Termux: GPL-3.0-or-later.
package com.termux.terminal;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Random;

/** The VT behaviour this project adds to or fixes in the base, by input bytes. */
public class PocketnixVtTest extends TerminalTestCase {

    private static final String ESC = "\033";
    private static final String BEL = "\007";
    private static final String ST = "\033\\";

    private String reply() {
        return mOutput.getOutputAndClear();
    }

    private void assertNoThrow(String input) {
        withTerminalSized(10, 3).enterString(input);
    }

    // DECSET 2026.

    public void testDecrqmOfSynchronizedOutput() {
        withTerminalSized(5, 3).enterString(ESC + "[?2026$p");
        assertEquals(ESC + "[?2026;2$y", reply());
        enterString(ESC + "[?2026h" + ESC + "[?2026$p");
        assertEquals(ESC + "[?2026;1$y", reply());
    }

    public void testRisEndsSynchronizedOutput() {
        withTerminalSized(5, 3).enterString(ESC + "[?2026ha");
        assertTrue(mTerminal.isSynchronizedOutput());
        assertFalse(mTerminal.takeSynchronizedOutputRelease());
        enterString(ESC + "c");
        assertFalse(mTerminal.isSynchronizedOutput());
        assertTrue(mTerminal.takeSynchronizedOutputRelease());
    }

    public void testSynchronizedOutputSplitAcrossFeeds() {
        withTerminalSized(5, 3).enterString(ESC + "[?20");
        enterString("26");
        enterString("h");
        assertTrue(mTerminal.isSynchronizedOutput());
    }

    // XTVERSION.

    public void testXtversionWithNoHostNamesThisProject() {
        withTerminalSized(5, 3).enterString(ESC + "[>q");
        assertEquals(ESC + "P>|pocketnix" + ST, reply());
        enterString(ESC + "[>0q");
        assertEquals(ESC + "P>|pocketnix" + ST, reply());
        enterString(ESC + "[>1q");
        assertEquals("", reply());
    }

    // Sixel.

    private void assertSixelThenPrints(String dcs) {
        withTerminalSized(80, 24).enterString(dcs + "x");
        assertEquals("x", mTerminal.getScreen().getTranscriptText());
    }

    public void testSixelForms() {
        String body = "#0;2;100;0;0#0~~~" + ST;
        assertSixelThenPrints(ESC + "Pq" + body);
        assertSixelThenPrints(ESC + "P0;1;0q" + body);
        assertSixelThenPrints(ESC + "P0;1;0;q" + body);
        assertSixelThenPrints(ESC + "P1q" + body);
        assertSixelThenPrints(ESC + "P1;2q" + body);
    }

    public void testASixelOfOnlyDataRunsDoesntOverflow() {
        StringBuilder sb = new StringBuilder(ESC + "P0;1;0q#0;2;100;0;0#0");
        while (sb.length() < 64 * 1024) sb.append("~~~~~~~~$~~~~~~~~-");
        assertSixelThenPrints(sb + ST);
    }

    public void testASixelOfOneLongRunDoesntOverflow() {
        StringBuilder sb = new StringBuilder(ESC + "Pq#0");
        while (sb.length() < 64 * 1024) sb.append('~');
        assertSixelThenPrints(sb + ST);
    }

    public void testBadSixelDataDoesntPrint() {
        assertSixelThenPrints(ESC + "Pq#999;9;9~~~~#0~~" + ST);
    }

    public void testOtherDcsIsIgnored() {
        assertSixelThenPrints(ESC + "Pzabc" + ST);
    }

    public void testASixelCutShortEndsAtTheNextEscape() {
        // What `chafa | head -c` leaves: the prompt after it starts with a CSI, and must print.
        assertSixelThenPrints(ESC + "Pq#0;2;100;0;0#0~~~" + ESC + "[0m");
    }

    public void testOtherDcsCutShortEndsAtTheNextEscape() {
        assertSixelThenPrints(ESC + "Pzabc" + ESC + "[0m");
    }

    public void testAnApcCutShortEndsAtTheNextEscape() {
        assertSixelThenPrints(ESC + "_Ga=T,f=100,t=d,m=1;" + b64("png") + ESC + "[0m");
    }

    public void testAnOscTitleCutShortEndsAtTheNextEscape() {
        assertSixelThenPrints(ESC + "]0;a title" + ESC + "[0m");
    }

    public void testAnApcCutShortByTwoEscapesEndsAtTheLast() {
        assertSixelThenPrints(ESC + "_Ga=T,f=100,t=d,m=1;" + b64("png") + ESC + ESC + "[0m");
    }

    public void testAnApcCutShortByAControlCodeKeepsTheEscape() {
        assertSixelThenPrints(ESC + "_Ga=T,f=100,t=d,m=1;" + b64("png") + ESC + "\r" + "[0m");
    }

    public void testADcsCutShortByAControlCodeKeepsTheEscape() {
        assertSixelThenPrints(ESC + "Pzabc" + ESC + "\r" + "[0m");
        assertSixelThenPrints(ESC + "Pq#0;2;100;0;0#0~~~" + ESC + "\n" + "[0m");
    }

    public void testAnOscCutShortLeavesAKittyChainAlone() {
        String all = b64("a png in two");
        withTerminalSized(10, 5);
        placeImagesInMemory();
        enterString(ESC + "_Ga=T,f=100,t=d,m=1;" + all.substring(0, 6) + ST);
        enterString(ESC + "]0;a title" + ESC + "[0m");
        enterString(ESC + "_Gm=0;" + all.substring(6) + ST);
        assertEquals(1, mPlaced.size());
        assertEquals("a png in two", new String(mImages.get(0)));
    }

    // Kitty graphics.

    private final List<int[]> mPlaced = new ArrayList<>();
    private final List<byte[]> mImages = new ArrayList<>();
    private final int[] mDelta = {1, 2};

    private void placeImagesInMemory() {
        mTerminal.setImagePlacerForTest((image, col, row, cellWidth, cellHeight, width, height, preserve) -> {
            mPlaced.add(new int[] {col, row, width, height, preserve ? 1 : 0});
            mImages.add(image);
            return mDelta.clone();
        });
    }

    private static String b64(String s) {
        return Base64.getEncoder().encodeToString(s.getBytes());
    }

    public void testKittyImageGoesToTheCursorAndMovesIt() {
        withTerminalSized(10, 5).enterString("ab");
        placeImagesInMemory();
        enterString(ESC + "_Ga=T,f=100,t=d;" + b64("png") + ST);
        assertEquals(1, mPlaced.size());
        assertEquals(2, mPlaced.get(0)[0]);
        assertEquals(0, mPlaced.get(0)[1]);
        assertEquals("natural width", 0, mPlaced.get(0)[2]);
        assertEquals("png", new String(mImages.get(0)));
        assertEquals("moved as an iTerm image moves it", 4, mTerminal.getCursorCol());
    }

    public void testKittyColumnsAndRowsSizeIt() {
        withTerminalSized(10, 5);
        placeImagesInMemory();
        enterString(ESC + "_Ga=T,f=100,t=d,c=2,r=1;" + b64("png") + ST);
        assertEquals(2 * INITIAL_CELL_WIDTH_PIXELS, mPlaced.get(0)[2]);
        assertEquals(INITIAL_CELL_HEIGHT_PIXELS, mPlaced.get(0)[3]);
        assertEquals("both given: fills them", 0, mPlaced.get(0)[4]);
    }

    public void testKittyChainTakesItsKeysFromTheFirstAndShowsAtTheLast() {
        String all = b64("a png in two");
        withTerminalSized(10, 5);
        placeImagesInMemory();
        enterString(ESC + "_Ga=T,f=100,t=d,m=1;" + all.substring(0, 6) + ST);
        assertEquals(0, mPlaced.size());
        enterString(ESC + "_Gm=0;" + all.substring(6) + ST);
        assertEquals(1, mPlaced.size());
        assertEquals("a png in two", new String(mImages.get(0)));
    }

    public void testKittyRefusals() {
        for (String refused : new String[] {
            ESC + "_Ga=T,f=24,t=d;AAAA" + ST,
            ESC + "_Ga=T,f=100,t=f;" + b64("/etc/passwd") + ST,
            ESC + "_Ga=T,f=100,t=s;" + b64("shm") + ST,
            ESC + "_Ga=T,f=100,t=d;!!!notbase64" + ST,
        }) {
            withTerminalSized(10, 5);
            placeImagesInMemory();
            mPlaced.clear();
            enterString(refused + "x");
            assertEquals(refused, 0, mPlaced.size());
            assertEquals(refused, "", reply());
            assertEquals(refused, "x", mTerminal.getScreen().getTranscriptText());
        }
    }

    public void testKittyDefaultActionShowsNothing() {
        withTerminalSized(10, 5);
        placeImagesInMemory();
        enterString(ESC + "_Gf=100,t=d;" + b64("png") + ST);
        assertEquals("the protocol's default is transmit, not display", 0, mPlaced.size());
    }

    private static final String A_PNG = Base64.getEncoder().encodeToString(new byte[] {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n', 0});

    public void testKittyAnswersWhoeverNamesAnId() {
        withTerminalSized(10, 5).enterString(ESC + "_Gi=31,a=q,t=d,f=100;" + A_PNG + ST);
        assertEquals(ESC + "_Gi=31;OK" + ST, reply());
        enterString(ESC + "_Gi=31,a=q,t=d,f=24;AAAA" + ST);
        assertTrue(reply().startsWith(ESC + "_Gi=31;ENOTSUP"));
        enterString(ESC + "_Gi=31,q=2,a=q,t=d,f=24;AAAA" + ST);
        assertEquals("q=2 silences errors", "", reply());
        enterString(ESC + "_Gi=31,q=1,a=q,t=d,f=100;" + A_PNG + ST);
        assertEquals("q=1 silences OK", "", reply());
        enterString(ESC + "_Ga=q,t=d,f=100;" + A_PNG + ST);
        assertEquals("no id, no answer", "", reply());
    }

    public void testKittyQueryTriesToLoadTheImage() {
        withTerminalSized(10, 5);
        placeImagesInMemory();
        enterString(ESC + "_Gi=1,a=q,f=100;" + b64("not a png") + ST);
        assertTrue(reply().startsWith(ESC + "_Gi=1;EBADPNG"));
        enterString(ESC + "_Gi=2,a=q,f=100;" + ST);
        assertTrue(reply().startsWith(ESC + "_Gi=2;ENODATA"));
        enterString(ESC + "_Gi=3,a=q,f=100;!!!!" + ST);
        assertTrue(reply().startsWith(ESC + "_Gi=3;EBADPNG"));
        String half = A_PNG.substring(0, 8);
        enterString(ESC + "_Gi=4,a=q,f=100,m=1;" + half + ST);
        assertEquals("", reply());
        enterString(ESC + "_Gm=0;" + A_PNG.substring(8) + ST);
        assertEquals(ESC + "_Gi=4;OK" + ST, reply());
        assertEquals("a query shows nothing", 0, mPlaced.size());
    }

    public void testKittyIdsReachThirtyTwoBits() {
        withTerminalSized(10, 5).enterString(ESC + "_Gi=4294967295,a=q,f=100;" + A_PNG + ST);
        assertEquals(ESC + "_Gi=4294967295;OK" + ST, reply());
        enterString(ESC + "_Gi=4294967296,a=q,f=100;" + A_PNG + ST);
        assertEquals("past the protocol's range is no id", "", reply());
    }

    public void testKittyNumberIsToldItsNewImagesId() {
        withTerminalSized(10, 5);
        placeImagesInMemory();
        enterString(ESC + "_GI=13,a=T,f=100;" + b64("png") + ST);
        String first = reply();
        assertTrue(first, first.matches("\\x1b_Gi=[1-9][0-9]*,I=13;OK\\x1b\\\\"));
        enterString(ESC + "_GI=13,a=T,f=100;" + b64("png") + ST);
        String second = reply();
        assertTrue(second, second.endsWith(",I=13;OK" + ST));
        assertFalse("numbers aren't unique, and ids are", first.equals(second));
    }

    public void testKittyIdAndNumberTogetherAreAnError() {
        withTerminalSized(10, 5);
        placeImagesInMemory();
        enterString(ESC + "_Gi=1,I=2,a=T,f=100;" + b64("png") + ST);
        assertTrue(reply().startsWith(ESC + "_Gi=1,I=2;EINVAL"));
        enterString(ESC + "_Gi=1,I=2,q=2,a=T,f=100;" + b64("png") + ST);
        assertEquals("", reply());
        assertEquals(0, mPlaced.size());
    }

    public void testKittySaysOkOnlyForAnImageItShowed() {
        withTerminalSized(10, 5);
        placeImagesInMemory();
        enterString(ESC + "_Gi=1,a=T,f=100;" + b64("png") + ST);
        assertEquals(ESC + "_Gi=1;OK" + ST, reply());
        int[] placed = mDelta.clone();
        mDelta[0] = 0;
        mDelta[1] = 0;
        int col = mTerminal.getCursorCol();
        enterString(ESC + "_Gi=2,a=T,f=100;" + b64("png") + ST);
        assertTrue(reply().startsWith(ESC + "_Gi=2;EBADPNG"));
        assertEquals(col, mTerminal.getCursorCol());
        enterString(ESC + "_Gi=3,q=1,a=T,f=100;" + b64("png") + ST);
        assertTrue("q=1 keeps errors", reply().startsWith(ESC + "_Gi=3;EBADPNG"));
        mDelta[0] = placed[0];
        mDelta[1] = placed[1];
    }

    public void testKittyRefusedChainSaysWhyAtItsEnd() {
        withTerminalSized(10, 5);
        placeImagesInMemory();
        enterString(ESC + "_Gi=1,a=T,f=24,m=1;AAAA" + ST);
        assertEquals("", reply());
        enterString(ESC + "_Gm=0;AAAA" + ST);
        assertTrue(reply().startsWith(ESC + "_Gi=1;ENOTSUP"));
        enterString(ESC + "_Gi=2,a=T,f=100,t=f,m=1;AAAA" + ST + ESC + "_Gm=0;AAAA" + ST);
        assertTrue(reply().startsWith(ESC + "_Gi=2;ENOTSUP"));
        assertEquals(0, mPlaced.size());
    }

    public void testKittyLaterChunksMaySetQuiet() {
        withTerminalSized(10, 5);
        placeImagesInMemory();
        enterString(ESC + "_Gi=1,a=T,f=100,m=1;" + b64("png").substring(0, 2) + ST + ESC + "_Gm=0,q=1;" + b64("png").substring(2) + ST);
        assertEquals("", reply());
        assertEquals(1, mPlaced.size());
    }

    public void testKittyRefusesCompression() {
        withTerminalSized(10, 5);
        placeImagesInMemory();
        enterString(ESC + "_Gi=1,a=T,f=100,o=z;" + b64("png") + ST);
        assertTrue(reply().startsWith(ESC + "_Gi=1;ENOTSUP"));
        assertEquals(0, mPlaced.size());
    }

    public void testKittyCursorStaysIfAsked() {
        withTerminalSized(10, 5);
        placeImagesInMemory();
        enterString("ab" + ESC + "_Ga=T,f=100,C=1;" + b64("png") + ST + "c");
        assertEquals(1, mPlaced.size());
        assertEquals("abc", mTerminal.getScreen().getTranscriptText());
    }

    public void testKittyRepliesWithAPlacementId() {
        withTerminalSized(10, 5);
        placeImagesInMemory();
        enterString(ESC + "_Gi=10,p=3,a=T,f=100;" + b64("png") + ST);
        assertEquals(ESC + "_Gi=10,p=3;OK" + ST, reply());
        enterString(ESC + "_Gi=10,p=3,a=p" + ST);
        assertTrue(reply().startsWith(ESC + "_Gi=10,p=3;ENOENT"));
    }

    public void testKittyFeatureQuerySaysWhatsSupported() {
        withTerminalSized(10, 5);
        enterString(ESC + "_Ga=q,i=31,e=T,f=100,C=1,U=1,c=2,t=d" + ST);
        String asked = reply();
        assertTrue(asked, asked.startsWith(ESC + "_Gi=31,e=T") && asked.endsWith(";OK" + ST));
        for (String key : new String[] {",f=100", ",C=1", ",c=2"}) assertTrue(asked, asked.contains(key));
        assertFalse("not supported, or default", asked.contains("U=") || asked.contains("t=d"));
        enterString(ESC + "_Ga=q,i=32,e=T,f=24,t=f" + ST);
        assertEquals("what's unsupported is left out", ESC + "_Gi=32,e=T;OK" + ST, reply());
        enterString(ESC + "_Ga=q,i=33,e=f" + ST);
        assertEquals("no e: no such action", ESC + "_Gi=33;OK" + ST, reply());
        enterString(ESC + "_Ga=q,e=T" + ST);
        assertEquals("no id, no answer", "", reply());
    }

    public void testKittyFeatureQueryLeavesAChainAlone() {
        withTerminalSized(10, 5);
        placeImagesInMemory();
        enterString(ESC + "_Ga=T,f=100,m=1;" + b64("png").substring(0, 2) + ST);
        enterString(ESC + "_Ga=q,i=31,e=T;ignored" + ST);
        assertEquals(ESC + "_Gi=31,e=T;OK" + ST, reply());
        enterString(ESC + "_Gm=0;" + b64("png").substring(2) + ST);
        assertEquals(1, mPlaced.size());
    }

    private TerminalBuffer withLongTranscript(int rows) {
        mTerminal = new TerminalEmulator(mOutput, 80, rows, INITIAL_CELL_WIDTH_PIXELS, INITIAL_CELL_HEIGHT_PIXELS, 2000, null);
        return mTerminal.getScreen();
    }

    /** {@code count} one-cell links in order from {@code first}, ten to a line. */
    private String linkCells(int first, int count) {
        StringBuilder sb = new StringBuilder();
        for (int i = first; i < first + count; i++) {
            sb.append(ESC + "]8;;http://a/").append(i).append(ST + "x" + ESC + "]8;;" + ST);
            if (i % 10 == 9) sb.append("\r\n");
        }
        return sb.toString();
    }

    private static long sweepOfAWholeBuffer(TerminalBuffer screen) {
        return screen.mTotalRows + screen.mTotalRows * (long) screen.mColumns + TerminalBuffer.MAX_HYPERLINKS;
    }

    public void testASweepThatFreesNothingIsPaidForByTheLinksAfterIt() {
        TerminalBuffer screen = withLongTranscript(24);
        int links = 4000;
        enterString(linkCells(0, links));
        assertEquals("all still on screen or in scrollback", links, screen.getHyperlinkCount());
        long visits = screen.getSweepVisits();
        assertTrue("it does sweep", visits > 0);
        assertTrue(visits + " visits", visits <= links * (long) TerminalBuffer.VISITS_PER_REQUEST + sweepOfAWholeBuffer(screen));
    }

    public void testALinkPastTheBoundIsJustText() {
        TerminalBuffer screen = withLongTranscript(24);
        int past = 500;
        enterString(linkCells(0, TerminalBuffer.MAX_HYPERLINKS + past));
        assertEquals(TerminalBuffer.MAX_HYPERLINKS, screen.getHyperlinkCount());
        int row = mTerminal.getCursorRow();
        // The last line written, whose cells came past the bound.
        int lastLine = (TerminalBuffer.MAX_HYPERLINKS + past) % 10 == 0 ? row - 1 : row;
        assertEquals('x', screen.getSelectedText(0, lastLine, 0, lastLine).charAt(0));
        assertNull(screen.getHyperlinkAt(0, lastLine));
        assertEquals(0, TextStyle.decodeEffect(screen.getStyleAt(lastLine, 0)) & TextStyle.CHARACTER_ATTRIBUTE_HYPERLINK);
        assertEquals("http://a/0", screen.getHyperlinkAt(0, -screen.getActiveTranscriptRows()));
    }

    public void testLinksWorkAgainOnceTheOldOnesAreGone() {
        TerminalBuffer screen = withLongTranscript(24);
        enterString(linkCells(0, TerminalBuffer.MAX_HYPERLINKS + 10));
        enterString(ESC + "[3J" + ESC + "[2J" + ESC + "[H");
        // However long the last sweep's still being paid for.
        enterString(linkCells(0, (int) (sweepOfAWholeBuffer(screen) / TerminalBuffer.VISITS_PER_REQUEST) + 1));
        enterString(ESC + "[H" + ESC + "]8;;http://again/" + ST + "y" + ESC + "]8;;" + ST);
        assertEquals("http://again/", screen.getHyperlinkAt(0, 0));
        assertTrue(screen.getHyperlinkCount() < TerminalBuffer.MAX_HYPERLINKS);
    }

    public void testLongUrlsAreBoundedByWhatTheyTake() {
        TerminalBuffer screen = withLongTranscript(24);
        StringBuilder url = new StringBuilder("http://a/");
        while (url.length() < 8000) url.append('a');
        StringBuilder sb = new StringBuilder();
        int links = TerminalBuffer.MAX_HYPERLINK_CHARS / url.length() + 20;
        for (int i = 0; i < links; i++) sb.append(ESC + "]8;;").append(url).append(ST + "x\r\n");
        enterString(sb.toString());
        assertEquals(TerminalBuffer.MAX_HYPERLINK_CHARS / url.length(), screen.getHyperlinkCount());
    }

    public void testAFullBufferDoesntSweepForEveryImage() {
        TerminalBuffer screen = withLongTranscript(24);
        int num = TerminalBuffer.TERMINAL_BITMAP__NUM_START;
        screen.putTerminalBitmapForTest(new TerminalBitmap(null, num, null, 1, 1, 0, new int[2]) {
            @Override
            long byteCount() {
                return TerminalBuffer.MAX_TOTAL_BITMAP_BYTES;
            }
        });
        screen.setChar(0, 0, '+', TextStyle.encodeTerminalBitmap(num, 0, 0));
        int images = 5000;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < images; i++) sb.append(ESC + "_Ga=T,f=100;" + b64("png") + ST);
        enterString(sb.toString());
        long visits = screen.getSweepVisits();
        assertTrue("it does sweep", visits > 0);
        long oneSweep = screen.mTotalRows + (long) screen.mColumns;
        assertTrue(visits + " visits", visits <= images * (long) TerminalBuffer.VISITS_PER_REQUEST + oneSweep);
    }

    public void testASixelStartIsRefusedWhenNothingMoreCanBePlaced() {
        TerminalBuffer screen = withLongTranscript(24);
        int num = TerminalBuffer.TERMINAL_BITMAP__NUM_START;
        screen.putTerminalBitmapForTest(new TerminalBitmap(null, num, null, 1, 1, 0, new int[2]) {
            @Override
            long byteCount() {
                return TerminalBuffer.MAX_TOTAL_BITMAP_BYTES;
            }
        });
        screen.setChar(0, 0, '+', TextStyle.encodeTerminalBitmap(num, 0, 0));
        enterString(ESC + "Pq~" + ST);
        assertTrue("a start asked", screen.getSweepVisits() > 0);
    }

    public void testHowManyBitmapsIsBounded() {
        TerminalBuffer screen = withLongTranscript(60);
        for (int i = 0; i < TerminalBuffer.MAX_BITMAPS; i++) {
            screen.putTerminalBitmapForTest(new TerminalBitmap(null, i, null, 1, 1, 0, new int[2]));
            screen.setChar(i % 80, i / 80, '+', TextStyle.encodeTerminalBitmap(i, 0, 0));
        }
        assertFalse(screen.bitmapsHaveRoom());
    }

    public void testBitmapNumbersStayInWhatAStyleHolds() {
        assertEquals(32767, TextStyle.getTerminalBitmapNum(TextStyle.encodeTerminalBitmap(TerminalBuffer.TERMINAL_BITMAP__NUM_END, 0, 0)));
        TerminalBuffer screen = withLongTranscript(24);
        int last = -1;
        for (int i = 0; i < 40000; i++) last = Math.max(last, screen.freeTerminalBitmapNumForTest());
        assertEquals(TerminalBuffer.TERMINAL_BITMAP__NUM_END, last);
    }

    /** A sixel's bookkeeping, with the bitmap's calls recorded: there are no real bitmaps on a JVM. */
    private static final class RecordingSixel extends TerminalSixel {
        int allocations;
        int width, height;
        long painted;

        RecordingSixel() {
            super(null);
        }

        @Override
        boolean allocate(int w, int h) {
            allocations++;
            width = w;
            height = h;
            return true;
        }

        @Override
        void paint(int x, int y, int bits, int repeat) {
            assertTrue("inside what's allocated", x + repeat <= width && y + SIXEL__LINE_LEN <= height);
            painted += repeat * (long) Integer.bitCount(bits);
        }
    }

    public void testASixelAllocatesNothingUntilItPaints() {
        RecordingSixel sixel = new RecordingSixel();
        assertTrue(sixel.readData('$', 1));
        assertTrue(sixel.readData('-', 1));
        assertEquals(0, sixel.allocations);
        assertNull(sixel.getBitmap());
        assertTrue(sixel.readData('~', 1));
        assertEquals(1, sixel.allocations);
    }

    public void testASixelsBitmapDoublesAsItGrows() {
        RecordingSixel sixel = new RecordingSixel();
        for (int line = 0; line < 2000; line++) {
            assertTrue(sixel.readData('~', 800));
            assertTrue(sixel.readData('-', 1));
        }
        assertEquals(12000, sixel.getHeight());
        assertTrue(sixel.allocations + " allocations", sixel.allocations <= 10);
    }

    public void testGrowthStopsAtWhatABitmapCanBe() {
        // android.jar's SDK_INT is 0, so its limit is the older one, of 100 MiB, or 26214400 pixels.
        assertEquals(201, TerminalSixel.grown(100, 101, 10));
        assertEquals(4000, TerminalSixel.grown(2000, 2100, 10));
        assertEquals(2621, TerminalSixel.grown(2000, 2100, 10000));
        assertEquals("what's needed, for allocating to refuse", 3000, TerminalSixel.grown(2000, 3000, 10000));
    }

    public void testASixelPastWhatABitmapCanBeIsDropped() {
        RecordingSixel sixel = new RecordingSixel();
        boolean took = true;
        int lines = 0;
        while (took && lines < 10000) {
            took = sixel.readData('~', TerminalSixel.SIXEL__MAX_REPEAT) && sixel.readData('-', 1);
            lines++;
        }
        assertFalse("8192 wide fits 26214400 pixels only so far down", took);
        assertTrue(lines + " lines", lines <= 3200 / TerminalSixel.SIXEL__LINE_LEN + 1);
    }

    public void testASixelPaintingOverItselfIsDropped() {
        RecordingSixel sixel = new RecordingSixel();
        boolean took = true;
        int passes = 0;
        while (took && passes < 100000) {
            took = sixel.readData('~', TerminalSixel.SIXEL__MAX_REPEAT) && sixel.readData('$', 1);
            passes++;
        }
        assertFalse(took);
        assertTrue(sixel.painted + " painted", sixel.painted <= TerminalSixel.maxPixelsPainted());
    }

    public void testTheBitmapsOnScreenAreBoundedTogether() {
        withTerminalSized(10, 5);
        TerminalBuffer screen = mTerminal.getScreen();
        assertTrue(screen.bitmapsHaveRoom());
        int num = TerminalBuffer.TERMINAL_BITMAP__NUM_START;
        screen.putTerminalBitmapForTest(new TerminalBitmap(null, num, null, 1, 1, 0, new int[2]) {
            @Override
            long byteCount() {
                return TerminalBuffer.MAX_TOTAL_BITMAP_BYTES;
            }
        });
        screen.setChar(0, 0, '+', TextStyle.encodeTerminalBitmap(num, 0, 0));
        assertFalse(screen.bitmapsHaveRoom());
        screen.setChar(0, 0, ' ', TextStyle.NORMAL);
        // The sweep that found it still in use has to be paid for before the next.
        boolean room = false;
        for (int i = 0; i < screen.mTotalRows && !room; i++) room = screen.bitmapsHaveRoom();
        assertTrue("gone from the screen, so it no longer counts", room);
    }

    public void testAnOversizedKittyMessageIsDroppedWhole() {
        StringBuilder sb = new StringBuilder(ESC + "_Ga=T,f=100,t=d;");
        for (int i = 0; i < KittyGraphics.MAX_MESSAGE_CHARS + 4096; i++) sb.append('A');
        withTerminalSized(10, 5);
        placeImagesInMemory();
        enterString(sb + ST + "x");
        assertEquals(0, mPlaced.size());
        assertEquals("x", mTerminal.getScreen().getTranscriptText());
    }

    public void testAnOversizedKittyChainIsDroppedAndCostsNoMore() {
        StringBuilder chunk = new StringBuilder();
        for (int i = 0; i < 1024 * 1024 - 64; i++) chunk.append('A');
        withTerminalSized(10, 5);
        placeImagesInMemory();
        for (int i = 0; i < KittyGraphics.MAX_IMAGE_CHARS / chunk.length() + 2; i++) {
            enterString(ESC + "_G" + (i == 0 ? "a=T,f=100,t=d," : "") + "m=1;" + chunk + ST);
        }
        enterString(ESC + "_Gm=0;AAAA" + ST + "x");
        assertEquals(0, mPlaced.size());
        assertEquals("x", mTerminal.getScreen().getTranscriptText());
    }

    public void testOtherApcIsIgnored() {
        withTerminalSized(5, 3).enterString(ESC + "_abc" + ST + "x");
        assertEquals("x", mTerminal.getScreen().getTranscriptText());
    }

    // OSC 8.

    private static String link(String url) {
        return ESC + "]8;;" + url + ST;
    }

    public void testLinkCoversItsCells() {
        withTerminalSized(10, 3).enterString(link("https://a.example") + "link" + link(""));
        TerminalBuffer b = mTerminal.getScreen();
        for (int col = 0; col < 4; col++) {
            assertEquals("https://a.example", b.getHyperlinkAt(col, 0));
            assertTrue((TextStyle.decodeEffect(b.getStyleAt(0, col)) & TextStyle.CHARACTER_ATTRIBUTE_HYPERLINK) != 0);
        }
        assertNull(b.getHyperlinkAt(4, 0));
    }

    public void testSgrResetLeavesALinkOpen() {
        withTerminalSized(10, 3).enterString("a" + link("U") + "b" + ESC + "[0mc" + link("") + "d");
        TerminalBuffer b = mTerminal.getScreen();
        assertNull(b.getHyperlinkAt(0, 0));
        assertEquals("U", b.getHyperlinkAt(1, 0));
        assertEquals("U", b.getHyperlinkAt(2, 0));
        assertNull(b.getHyperlinkAt(3, 0));
    }

    public void testALinkFollowsReflow() {
        withTerminalSized(10, 3).enterString("abcd" + link("U") + "link" + link(""));
        mTerminal.resize(5, 3, INITIAL_CELL_WIDTH_PIXELS, INITIAL_CELL_HEIGHT_PIXELS);
        assertLineIs(0, "abcdl");
        assertLineIs(1, "ink  ");
        TerminalBuffer b = mTerminal.getScreen();
        assertEquals("U", b.getHyperlinkAt(0, 1));
        List<TerminalBuffer.Hyperlink> links = b.getHyperlinks();
        assertEquals(1, links.size());
        assertEquals(0, links.get(0).row);
        assertEquals(4, links.get(0).col);
    }

    public void testALinkReachesTheLastColumn() {
        withTerminalSized(5, 3).enterString("ab" + link("U") + "cde" + link(""));
        assertEquals("U", mTerminal.getScreen().getHyperlinkAt(4, 0));
    }

    public void testEraseRemovesALink() {
        withTerminalSized(10, 3).enterString(link("U") + "text" + link("") + ESC + "[2J");
        assertNull(mTerminal.getScreen().getHyperlinkAt(0, 0));
        assertTrue(mTerminal.getScreen().getHyperlinks().isEmpty());
    }

    public void testRisClosesALink() {
        withTerminalSized(10, 3).enterString(link("U") + ESC + "cb");
        assertNull(mTerminal.getScreen().getHyperlinkAt(0, 0));
    }

    public void testALinkInHistoryIsFoundAtANegativeRow() {
        withTerminalSized(10, 2).enterString(link("U") + "l" + link("") + "\r\none\r\ntwo\r\nthree");
        TerminalBuffer b = mTerminal.getScreen();
        List<TerminalBuffer.Hyperlink> links = b.getHyperlinks();
        assertEquals(1, links.size());
        assertTrue("row " + links.get(0).row, links.get(0).row < 0);
        assertEquals("U", b.getHyperlinkAt(0, links.get(0).row));
    }

    public void testLinksAreListedNewestFirst() {
        withTerminalSized(10, 3).enterString(link("a") + "1" + link("") + link("b") + "2" + link("") + link("c") + "3");
        List<TerminalBuffer.Hyperlink> links = mTerminal.getScreen().getHyperlinks();
        assertEquals(3, links.size());
        assertEquals("c", links.get(0).url);
        assertEquals("b", links.get(1).url);
        assertEquals("a", links.get(2).url);
    }

    public void testAWideCharacterTapsToItsLinkInBothColumns() {
        withTerminalSized(10, 3).enterString(link("U") + "漢" + link(""));
        assertEquals("U", mTerminal.getScreen().getHyperlinkAt(0, 0));
        assertEquals("U", mTerminal.getScreen().getHyperlinkAt(1, 0));
    }

    public void testACombiningMarkKeepsItsBaseCellsLink() {
        withTerminalSized(10, 3).enterString(link("U") + "e" + link("") + "́");
        assertEquals("U", mTerminal.getScreen().getHyperlinkAt(0, 0));
    }

    public void testALinkUnderTheAlternateStaysAndIsntListedThere() {
        withTerminalSized(10, 3).enterString(link("U") + "main" + link("") + ESC + "[?1049h");
        assertTrue(mTerminal.getScreen().getHyperlinks().isEmpty());
        assertEquals("U", mTerminal.getMainBuffer().getHyperlinkAt(0, 0));
    }

    // Notifications, clipboard, colours.

    private final List<String[]> mNotifications = new ArrayList<>();

    private void catchNotifications() {
        mTerminal = new TerminalEmulator(new MockTerminalOutput() {
            @Override
            public void onNotify(String title, String body) {
                mNotifications.add(new String[] {title, body});
            }
        }, 10, 3, INITIAL_CELL_WIDTH_PIXELS, INITIAL_CELL_HEIGHT_PIXELS, 10, null);
    }

    private void feed(String s) {
        byte[] b = s.getBytes();
        mTerminal.append(b, b.length);
    }

    public void testNotifications() {
        catchNotifications();
        feed(ESC + "]9;hello" + BEL);
        assertNull(mNotifications.get(0)[0]);
        assertEquals("hello", mNotifications.get(0)[1]);
        feed(ESC + "]9;4;1" + BEL);
        assertEquals("a numeric form isn't one", 1, mNotifications.size());
        feed(ESC + "]777;notify;T;B" + BEL);
        assertEquals("T", mNotifications.get(1)[0]);
        assertEquals("B", mNotifications.get(1)[1]);
        feed(ESC + "]777;notify;T" + BEL);
        assertEquals("T", mNotifications.get(2)[0]);
        assertEquals("", mNotifications.get(2)[1]);
    }

    public void testClipboardQueryTouchesNothing() {
        withTerminalSized(10, 3).enterString(ESC + "]52;c;?" + BEL);
        assertTrue(mOutput.clipboardPuts.isEmpty());
        assertEquals("", reply());
    }

    public void testClipboardTakesMimeBase64AndStaysOffTheScreen() {
        withTerminalSized(10, 3).enterString(ESC + "]52;c;aGVsbG8g\r\nY2xpcA==" + BEL);
        assertEquals("hello clip", mOutput.clipboardPuts.get(0));
        assertEquals("", mTerminal.getScreen().getTranscriptText());
        assertEquals(0, mTerminal.getCursorRow());
    }

    public void testAClipboardPastItsLimitDoesntPrint() {
        StringBuilder sb = new StringBuilder(ESC + "]52;c;");
        for (int i = 0; i < 200 * 1024; i++) sb.append('A');
        withTerminalSized(10, 3).enterString(sb + BEL + "x");
        assertTrue(mOutput.clipboardPuts.isEmpty());
        assertEquals("x", mTerminal.getScreen().getTranscriptText());
    }

    public void testBadColourResetsDontThrow() {
        for (String osc : new String[] {"104;300", "104;x", "104;-1", "104;1;;x;2000"}) assertNoThrow(ESC + "]" + osc + BEL);
    }

    public void testShortIterm() {
        assertNoThrow(ESC + "]1337;ab" + BEL);
        assertNoThrow(ESC + "]1337" + BEL);
    }

    public void testReportCellSize() {
        withTerminalSized(10, 3).enterString(ESC + "]1337;ReportCellSize" + BEL);
        assertEquals(ESC + "]1337;ReportCellSize=" + INITIAL_CELL_HEIGHT_PIXELS + ";" + INITIAL_CELL_WIDTH_PIXELS + BEL, reply());
    }

    public void testEachEmulatorHoldsItsOwnTheme() {
        int[] theme = TerminalColors.COLOR_SCHEME.mDefaultColors.clone();
        theme[3] = 0xff123456;
        withTerminalSized(10, 3);
        mTerminal.mColors.setDefaults(theme);
        assertEquals(0xff123456, mTerminal.mColors.mCurrentColors[3]);
        enterString(ESC + "]4;3;#000000" + BEL + ESC + "c");
        assertEquals(0xff123456, mTerminal.mColors.mCurrentColors[3]);
        assertFalse(0xff123456 == TerminalColors.COLOR_SCHEME.mDefaultColors[3]);
    }

    // Cursor.

    public void testDecrcRestoresVisibility() {
        withTerminalSized(5, 3).enterString(ESC + "7" + ESC + "[?25l" + ESC + "8");
        assertTrue(mTerminal.isCursorEnabled());
        enterString(ESC + "[?25l" + ESC + "7" + ESC + "[?25h" + ESC + "8");
        assertFalse(mTerminal.isCursorEnabled());
    }

    public void testLeavingTheAlternateRestoresVisibility() {
        withTerminalSized(5, 3).enterString(ESC + "[?1049h" + ESC + "[?25l" + ESC + "[?1049l");
        assertTrue(mTerminal.isCursorEnabled());
    }

    public void testRisRearmsBlink() {
        withTerminalSized(5, 3);
        mTerminal.setCursorBlinkingEnabled(true);
        mTerminal.setCursorBlinkState(false);
        assertFalse(mTerminal.shouldCursorBeVisible());
        enterString(ESC + "c");
        assertTrue(mTerminal.shouldCursorBeVisible());
    }

    // Robustness.

    public void testAWideCharacterWithOneColumnIsDropped() {
        withTerminalSized(1, 1).enterString("漢");
        assertEquals("", mTerminal.getScreen().getTranscriptText());
    }

    public void testAReusedRowIsNotWrapped() {
        TerminalBuffer buffer = new TerminalBuffer(3, 3, 3);
        buffer.setChar(0, 0, 'a', TextStyle.NORMAL);
        buffer.setLineWrap(0);
        for (int i = 0; i < 3; i++) buffer.scrollDownOneLine(0, 3, TextStyle.NORMAL);
        buffer.setChar(0, 0, 'c', TextStyle.NORMAL);
        buffer.setChar(0, 1, 'd', TextStyle.NORMAL);
        buffer.setChar(0, 2, 'e', TextStyle.NORMAL);
        assertEquals("c\nd\ne", buffer.getTranscriptText());
    }

    private static final String[] SEQUENCE_STARTS = {
        "\033", "\033[", "\033[?", "\033[>", "\033[$", "\033[!", "\033[\"", "\033['", "\033[*", "\033[ ", "\033[<", "\033[=",
        "\033]", "\033]0;", "\033]4;", "\033]8;;", "\033]9;", "\033]10;", "\033]11;?", "\033]52;c;", "\033]104;", "\033]777;notify;", "\033]1337;",
        "\033]1337;File=inline=1:", "\033]1337;MultipartFile=inline=1", "\033]1337;FilePart=", "\033]1337;FileEnd",
        "\033P", "\033Pq", "\033P0;1;0q", "\033P$q", "\033P+q", "\033_", "\033_G", "\033_Ga=T,f=100,t=d;", "\033_Ga=T,f=100,t=d,m=1;", "\033#", "\033(", "\033)", "\033%",
    };

    private static final String[] NUMBERS = {"", "0", "1", "2", "3", "9", "25", "47", "1000", "1049", "2026", "9999", "99999", "2147483647", "2147483648", "-1", ";;", ":", "300"};

    private static final String[] ENDINGS = {"", "\007", "\033\\", "\033", "\030", "\032", "\r\n", "x"};

    /** A guest controls these bytes, and the app's death is the VM's. */
    public void testNothingThrowsAtAnySize() {
        Random random = new Random(0x7e57);
        int[][] sizes = {{1, 1}, {1, 3}, {3, 1}, {2, 2}, {5, 4}, {80, 24}};
        String finals = "@ABCDEFGHIJKLMNOPQRSTUVWXYZ[\\]^_`abcdefghijklmnopqrstuvwxyz{|}~$;?#!\"-";
        for (int[] size : sizes) {
            withTerminalSized(size[0], size[1]);
            for (int i = 0; i < 4000; i++) {
                StringBuilder sb = new StringBuilder(SEQUENCE_STARTS[random.nextInt(SEQUENCE_STARTS.length)]);
                int args = random.nextInt(5);
                for (int a = 0; a < args; a++) {
                    sb.append(NUMBERS[random.nextInt(NUMBERS.length)]);
                    if (a + 1 < args) sb.append(';');
                }
                sb.append(finals.charAt(random.nextInt(finals.length())));
                sb.append(ENDINGS[random.nextInt(ENDINGS.length)]);
                if (random.nextInt(4) == 0) sb.append("漢é😀");
                byte[] bytes = sb.toString().getBytes();
                mTerminal.append(bytes, bytes.length);
                if (i % 500 == 0) mTerminal.resize(1 + random.nextInt(size[0] + 2), 1 + random.nextInt(size[1] + 2), 10, 20);
            }
            mTerminal.getScreen().getTranscriptText();
            mTerminal.getScreen().getHyperlinks();
        }
    }

    public void testRawBytesDontThrowAtAnySize() {
        Random random = new Random(0x1dea);
        int[][] sizes = {{1, 1}, {2, 1}, {1, 2}, {3, 3}, {40, 10}};
        for (int[] size : sizes) {
            withTerminalSized(size[0], size[1]);
            byte[] bytes = new byte[4096];
            for (int i = 0; i < 200; i++) {
                random.nextBytes(bytes);
                mTerminal.append(bytes, bytes.length);
                if (i % 40 == 0) mTerminal.reset();
            }
        }
    }

    public void testASixelKeepsItsPaintedSizeNotItsWorkingBitmaps() {
        // 272x264 is 16x8 cells of 17x33; the decoder's working bitmap has grown past it on both sides.
        int[] size = TerminalBitmap.constrainedSize(544, 424, 272, 264, 17, 33, 80);
        assertEquals(272, size[0]);
        assertEquals(264, size[1]);
        assertNull("already that size", TerminalBitmap.constrainedSize(272, 264, 272, 264, 17, 33, 80));
        assertEquals("cut to the columns left", 17 * 10, TerminalBitmap.constrainedSize(272, 264, 272, 264, 17, 33, 10)[0]);
    }
}
