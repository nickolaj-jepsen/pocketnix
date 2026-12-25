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

    private val hintSize = HINT_SP * resources.displayMetrics.density * resources.configuration.fontScale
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
        contentDescription = HINT.joinToString(". ")
    }

    override fun onDraw(canvas: Canvas) {
        paint.textSize = hintSize
        val wide = HINT.maxOf(paint::measureText)
        if (wide > width * HINT_WIDTH) paint.textSize = hintSize * width * HINT_WIDTH / wide
        val line = paint.textSize * HINT_LINE
        HINT.forEachIndexed { i, s -> canvas.drawText(s, width / 2f, height / 2f + line * (i - (HINT.size - 1) / 2f), paint) }
    }

    override fun onCheckIsTextEditor(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? = connect(outAttrs)

    private companion object {
        val HINT = listOf(
            "Drag to move, tap to click",
            "Hold to right-click, or hold and move to drag",
            "Two fingers scroll, a two-finger tap right-clicks"
        )
        const val HINT_SP = 14f

        // A line's height, by the text's size.
        const val HINT_LINE = 1.6f

        // The most of the pad's width the hint takes.
        const val HINT_WIDTH = 0.9f
    }
}
