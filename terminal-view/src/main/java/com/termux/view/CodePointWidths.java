// Written for pocketnix, not from upstream Termux: GPL-3.0-or-later.
package com.termux.view;

import java.util.Arrays;

/**
 * Widths of code points for one font: an open-addressed table with no boxing, as it's read for each non-ASCII cell of
 * each frame. Bounded; full, it starts over, and a guest's most varied text only costs measuring again.
 */
final class CodePointWidths {

    private static final int CAPACITY = 4096;
    private static final int MAX_ENTRIES = CAPACITY / 2;
    private static final int EMPTY = -1;

    private final int[] mKeys = new int[CAPACITY];
    private final float[] mValues = new float[CAPACITY];
    private int mSize;

    CodePointWidths() {
        Arrays.fill(mKeys, EMPTY);
    }

    /** The width remembered for {@code codePoint}, or NaN. */
    float get(int codePoint) {
        for (int i = slot(codePoint); ; i = (i + 1) & (CAPACITY - 1)) {
            int key = mKeys[i];
            if (key == codePoint) return mValues[i];
            if (key == EMPTY) return Float.NaN;
        }
    }

    void put(int codePoint, float width) {
        if (mSize >= MAX_ENTRIES) {
            Arrays.fill(mKeys, EMPTY);
            mSize = 0;
        }
        int i = slot(codePoint);
        while (mKeys[i] != EMPTY && mKeys[i] != codePoint) i = (i + 1) & (CAPACITY - 1);
        if (mKeys[i] == EMPTY) mSize++;
        mKeys[i] = codePoint;
        mValues[i] = width;
    }

    /** How many are held. */
    int size() {
        return mSize;
    }

    private static int slot(int codePoint) {
        return (codePoint * 0x9E3779B1) >>> 20;
    }
}
