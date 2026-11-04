// Written for pocketnix, not from upstream Termux: GPL-3.0-or-later.
package com.termux.view;

/** Which cell lies under a point of the view. */
final class CellLocator {

    private CellLocator() {}

    /**
     * The cell at view-relative pixels, with the view scrolled to {@code topRow}.
     *
     * @param lineSpacingAndAscent the renderer's line spacing plus its (negative) ascent, where the first row starts
     * @param history the rows of scrollback
     * @return {column, external row}, negative for scrollback, or null outside the buffer
     */
    static int[] cellAt(float x, float y, float fontWidth, int lineSpacing, int lineSpacingAndAscent, int topRow, int columns, int rows, int history) {
        if (x < 0) return null;
        int column = (int) (x / fontWidth);
        if (column >= columns) return null;
        int row = (int) Math.floor((y - lineSpacingAndAscent) / lineSpacing) + topRow;
        if (row < -history || row >= rows) return null;
        return new int[] {column, row};
    }
}
