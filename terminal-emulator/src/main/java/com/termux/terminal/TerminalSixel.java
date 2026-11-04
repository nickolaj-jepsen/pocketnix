// Modified by the pocketnix project, 2026-11-04: a bitmap that's allocated by what's painted and grows geometrically; a bound on what an image paints; runs painted a row at a time.
package com.termux.terminal;

import android.graphics.Bitmap;

/**
 * A terminal sixel received via `DCS q s..s ST` or `DCS P1; P2; P3; q s..s ST`.
 *
 * **See Also:**
 * - `TerminalEmulator.ESC_DCS__SIXEL`
 * - https://vt100.net/docs/vt3xx-gp/chapter14.html
 * - https://en.wikipedia.org/wiki/Sixel
 * - https://www.digiater.nl/openvms/decus/vax90b1/krypton-nasa/all-about-sixels.text
 */
public class TerminalSixel {

    public static final String LOG_TAG = "TerminalSixel";



    public static final int[] SIXEL__INITIAL_COLOR_MAP = {
        0xFF000000, 0xFF3333CC, 0xFFCC2323, 0xFF33CC33, 0xFFCC33CC, 0xFF33CCCC, 0xFFCCCC33, 0xFF777777,
        0xFF444444, 0xFF565699, 0xFF994444, 0xFF569956, 0xFF995699, 0xFF569999, 0xFF999956, 0xFFCCCCCC
    };

    /**
     * A sixel is a group of six pixels in a vertical column.
     */
    public static final int SIXEL__LINE_LEN = 6;

    /**
     * The amount of extra dimension added when resizing a sixel when receiving more image data.
     */
    public static final int SIXEL__BITMAP_RESIZE_EXTRA_DIMENSION = 100;

    /**
     * The max value for the sixel Graphics Repeat Introducer.
     *
     * The value `8192` can support 8K images, see also {@link TerminalBitmap#MAX_BITMAP_SIZE}.
     *
     * Each repeat creates a new sixel line of `1x6` pixels, where `6` is the {@link #SIXEL__LINE_LEN}.
     *
     *  - https://vt100.net/docs/vt3xx-gp/chapter14.html#S14.3.1
     */
    public static final int SIXEL__MAX_REPEAT = 8192;



    protected final TerminalSessionClient mClient;

    protected Bitmap mBitmap;

    /** The size the bitmap has, 0 before anything's painted. */
    private int mCapacityWidth;
    private int mCapacityHeight;

    private long mPixelsPainted;

    /** A run of one colour, for {@link Bitmap#setPixels}. */
    private int[] mRun;

    protected int mWidth;
    protected int mHeight;

    protected int mCurX;
    protected int mCurY;

    protected final int[] mColorMap;
    protected int mColor;



    protected TerminalSixel(TerminalSessionClient client) {
        mClient = client;

        mWidth = 0;
        mHeight = 0;

        mCurX = 0;
        mCurY = 0;

        mColorMap = new int[256];
        System.arraycopy(SIXEL__INITIAL_COLOR_MAP, 0, mColorMap, 0, 16);
        mColor = mColorMap[0];
    }



    /** A sixel with nothing painted, which has no bitmap yet. */
    public static TerminalSixel build(TerminalSessionClient client) {
        return new TerminalSixel(client);
    }



    public TerminalSessionClient getClient() {
        return mClient;
    }


    public Bitmap getBitmap() {
        return mBitmap;
    }


    public int getWidth() {
        return mWidth;
    }

    public int getHeight() {
        return mHeight;
    }


    public int getCurX() {
        return mCurX;
    }

    public int getCurY() {
        return mCurY;
    }


    public int[] getColorMap() {
        return mColorMap;
    }

    public int getColor() {
        return mColor;
    }



    public boolean readData(int codePoint, int repeat) {
        if (repeat > TerminalSixel.SIXEL__MAX_REPEAT) {
            Logger.logError(mClient, LOG_TAG, "The sixel repeat value " + repeat + " is greater than max repeat value " + TerminalSixel.SIXEL__MAX_REPEAT);
            return false;
        }

        // Graphics Carriage Return `$`.
        // > The $ (2/4) character indicates the end of the sixel line. The active position returns
        // > to the left page border of the same sixel line. You can use this character to overprint lines.
        // - https://vt100.net/docs/vt3xx-gp/chapter14.html#S14.3.4
        if (codePoint == '$') {
            mCurX = 0;
            return true;
        }

        // Graphics New Line `-`.
        // > The - (2/13) character indicates the end of a sixel line. The active position moves to
        // > the left margin of the next sixel line.
        // - https://vt100.net/docs/vt3xx-gp/chapter14.html#S14.3.5
        if (codePoint == '-') {
            mCurX = 0;
            mCurY += SIXEL__LINE_LEN;
            return true;
        }

        // Sixel data characters are in the range of `?` (0x3F) to `~` (0x7E).
        // > Each sixel data character represents six vertical pixels of data. Each sixel data character
        // > represents a binary value equal to the character code value minus hex 3F.
        // - https://vt100.net/docs/vt3xx-gp/chapter14.html#S14.2.1
        if (repeat > 0 && codePoint >= '?' && codePoint <= '~') {
            int b = codePoint - '?';
            mPixelsPainted += repeat * (long) Integer.bitCount(b);
            if (mPixelsPainted > maxPixelsPainted()) {
                Logger.logError(mClient, LOG_TAG, "A sixel image painted over itself past " + maxPixelsPainted() + " pixels");
                return false;
            }
            if (!ensureSize(mCurX + repeat, mCurY + SIXEL__LINE_LEN)) {
                return false;
            }
            if (mCurY + SIXEL__LINE_LEN > mHeight) {
                mHeight = mCurY + SIXEL__LINE_LEN;
            }

            paint(mCurX, mCurY, b, repeat);
            mCurX += repeat;
            if (mCurX > mWidth) {
                mWidth = mCurX;
            }
        }

        return true;
    }

    /**
     * The most pixels one image may paint. Twice what fits a bitmap, as encoders write each pixel once, in its colour: past
     * that it's a few bytes of `$!8192~` repeated, painting the same pixels on the main thread.
     */
    static long maxPixelsPainted() {
        return 2L * TerminalBitmap.MAX_BITMAP_SIZE / 4;
    }

    private boolean ensureSize(long neededWidth, long neededHeight) {
        if (neededWidth <= mCapacityWidth && neededHeight <= mCapacityHeight) return true;
        // Past the most a bitmap can be, which allocate refuses.
        if (neededWidth * neededHeight > TerminalBitmap.MAX_BITMAP_SIZE / 4) {
            Logger.logError(mClient, LOG_TAG, "A sixel image of " + neededWidth + "x" + neededHeight + " is over the max bitmap size");
            return false;
        }
        int width = neededWidth <= mCapacityWidth ? mCapacityWidth : grown(mCapacityWidth, (int) neededWidth, Math.max(mCapacityHeight, (int) neededHeight));
        int height = neededHeight <= mCapacityHeight ? mCapacityHeight : grown(mCapacityHeight, (int) neededHeight, width);
        if (!allocate(width, height)) return false;
        mCapacityWidth = width;
        mCapacityHeight = height;
        return true;
    }

    /**
     * The new length of a side of {@code current} that has to reach {@code needed}, when the other side is {@code other}:
     * doubled, so that the copies an image's growth takes stay in proportion to its size, as far as a bitmap can go.
     */
    static int grown(int current, int needed, int other) {
        long wanted = Math.max(needed + (long) SIXEL__BITMAP_RESIZE_EXTRA_DIMENSION, current * 2L);
        long most = TerminalBitmap.MAX_BITMAP_SIZE / 4 / Math.max(other, 1);
        return (int) Math.max(needed, Math.min(wanted, most));
    }

    /** Makes the bitmap this size, keeping what's on it. */
    boolean allocate(int width, int height) {
        if (mBitmap != null) {
            mBitmap = TerminalBitmap.resizeBitmap(LOG_TAG, "sixel", mClient, mBitmap, width, height);
            return mBitmap != null;
        }
        try {
            mBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            return mBitmap != null;
        } catch (Throwable t) {
            if (t instanceof OutOfMemoryError) System.gc();
            Logger.logError(mClient, LOG_TAG, "Create sixel bitmap for" +
                " width " + width + " with height " + height + " failed: " + t.getMessage());
            return false;
        }
    }

    /** Paints the set bits of {@code bits} in the current colour, for {@code repeat} columns from ({@code x}, {@code y}). */
    void paint(int x, int y, int bits, int repeat) {
        if (repeat > 1 && (mRun == null || mRun.length < repeat)) mRun = new int[Math.max(repeat, 256)];
        if (repeat > 1) java.util.Arrays.fill(mRun, 0, repeat, mColor);
        for (int i = 0; i < SIXEL__LINE_LEN; i++) {
            if ((bits & (1 << i)) == 0) continue;
            // A repeat can be thousands of pixels from a few bytes, so not a native call each.
            if (repeat == 1) {
                mBitmap.setPixel(x, y + i, mColor);
            } else {
                mBitmap.setPixels(mRun, 0, repeat, x, y + i, repeat, 1);
            }
        }
    }

    public void setColor(int color) {
        if (color >= 0 && color < mColorMap.length) {
            mColor = mColorMap[color];
        }
    }

    public void setRGBColor(int color, int r, int g, int b) {
        if (color >= 0 && color < mColorMap.length) {
            int red = Math.min(255, r * 255/100);
            int green = Math.min(255, g * 255/100);
            int blue = Math.min(255, b * 255/100);
            mColor = 0xff000000 + (red << 16) + (green << 8) + blue;
            mColorMap[color] = mColor;
        }
    }

}
