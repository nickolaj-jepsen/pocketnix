package dev.nickolaj.pocketnix.gui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection

/**
 * The phone's part of a window that shows on a monitor: a black trackpad,
 * and a text editor to Android, whose keyboard input goes through [connect].
 */
internal class PadView(context: Context) : View(context) {
    /** Makes the keyboard's connection. */
    var connect: (EditorInfo) -> InputConnection? = { null }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.GRAY
        textAlign = Paint.Align.CENTER
    }

    init {
        setBackgroundColor(Color.BLACK)
        isFocusable = true
        isFocusableInTouchMode = true
        // A hardware key leaves touch mode, and the focus highlight would tint the whole pad.
        defaultFocusHighlightEnabled = false
        contentDescription = SPOKEN
    }

    override fun onDraw(canvas: Canvas) {
        // Here, as the pad outlives a change of the phone's font size.
        val size = HINT_SP * resources.displayMetrics.density * resources.configuration.fontScale
        paint.textSize = size
        paint.textSize = hintSize(size, HINT.maxOf(paint::measureText), width, height)
        val line = paint.textSize * HINT_LINE
        HINT.forEachIndexed { i, s -> canvas.drawText(s, width / 2f, height / 2f + line * (i - (HINT.size - 1) / 2f), paint) }
    }

    override fun onCheckIsTextEditor(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? = connect(outAttrs)

    internal companion object {
        private val HINT = listOf(
            "Drag to move, tap to click",
            "Hold to right-click, or hold and move to drag",
            "Two fingers scroll, a two-finger tap right-clicks"
        )
        private const val HINT_SP = 14f

        // A line's height, by the text's size.
        private const val HINT_LINE = 1.6f

        // The most of the pad's width the hint takes.
        private const val HINT_WIDTH = 0.9f

        /** What a screen reader says of the pad. */
        val SPOKEN = (listOf("Trackpad for the window on the monitor") + HINT).joinToString(". ")

        /** The hint's text size on a pad [width] by [height]: [size], at which its longest line is [wide], or as much of that as fits. */
        fun hintSize(size: Float, wide: Float, width: Int, height: Int): Float = size * minOf(1f, width * HINT_WIDTH / wide, height / (size * HINT_LINE * HINT.size))
    }
}
