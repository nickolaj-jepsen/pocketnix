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
        contentDescription = HINT
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // Posted: it takes focus only once it's laid out.
        post { requestFocus() }
    }

    override fun onDraw(canvas: Canvas) {
        paint.textSize = hintSize
        val wide = paint.measureText(HINT)
        if (wide > width * HINT_WIDTH) paint.textSize = hintSize * width * HINT_WIDTH / wide
        canvas.drawText(HINT, width / 2f, height / 2f, paint)
    }

    override fun onCheckIsTextEditor(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? = connect(outAttrs)

    private companion object {
        const val HINT = "Drag to move, tap to click, two fingers to scroll"
        const val HINT_SP = 14f

        // The most of the pad's width the hint takes.
        const val HINT_WIDTH = 0.9f
    }
}
