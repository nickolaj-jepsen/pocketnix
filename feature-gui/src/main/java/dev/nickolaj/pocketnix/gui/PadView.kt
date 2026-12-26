package dev.nickolaj.pocketnix.gui

import android.R.color as system
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import kotlin.math.roundToInt

/**
 * The phone's part of a window that shows on a monitor: a framed trackpad,
 * and a text editor to Android, whose keyboard input goes through [connect].
 */
internal class PadView(context: Context) : View(context) {
    /** Makes the keyboard's connection. */
    var connect: (EditorInfo) -> InputConnection? = { null }

    private val surfaceBg = dynamicColor(system.system_surface_container_lowest_dark, Color.BLACK)
    private val padFill = dynamicColor(system.system_surface_container_low_dark, Color.rgb(0x14, 0x14, 0x18))
    private val padOutline = dynamicColor(system.system_outline_variant_dark, Color.rgb(0x3a, 0x3a, 0x42))
    private val hintColor = dynamicColor(system.system_on_surface_variant_dark, Color.GRAY)
    private val touchColor = dynamicColor(system.system_primary_dark, Color.WHITE)

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = padFill }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = padOutline
        style = Paint.Style.STROKE
    }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = hintColor
        textAlign = Paint.Align.CENTER
    }
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = touchColor }
    private val padRect = RectF()

    private var hintAlpha = 1f
    private var faded = false
    private var fadeAnim: ValueAnimator? = null
    private var touching = false
    private var touchX = 0f
    private var touchY = 0f

    init {
        setBackgroundColor(surfaceBg)
        isFocusable = true
        isFocusableInTouchMode = true
        // A hardware key leaves touch mode, and the focus highlight would tint the whole pad.
        defaultFocusHighlightEnabled = false
        contentDescription = SPOKEN
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touching = true
                touchX = event.x
                touchY = event.y
                fadeHint()
                invalidate()
            }

            MotionEvent.ACTION_MOVE -> {
                touchX = event.x
                touchY = event.y
                invalidate()
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                touching = false
                invalidate()
            }
        }
        return super.dispatchTouchEvent(event)
    }

    private fun fadeHint() {
        if (faded) return
        faded = true
        fadeAnim?.cancel()
        fadeAnim = ValueAnimator.ofFloat(hintAlpha, HINT_REST_ALPHA).apply {
            duration = HINT_FADE_MS
            addUpdateListener {
                hintAlpha = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        fadeAnim?.cancel()
        fadeAnim = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val density = resources.displayMetrics.density
        val inset = PAD_INSET_DP * density
        val corner = PAD_CORNER_DP * density
        if (width > 2 * inset && height > 2 * inset) {
            padRect.set(inset, inset, width - inset, height - inset)
            canvas.drawRoundRect(padRect, corner, corner, bgPaint)
            borderPaint.strokeWidth = density
            borderPaint.alpha = if (touching) 180 else 96
            canvas.drawRoundRect(padRect, corner, corner, borderPaint)
        }
        // Here, as the pad outlives a change of the phone's font size.
        val size = HINT_SP * density * resources.configuration.fontScale
        paint.textSize = size
        paint.textSize = hintSize(size, HINT.maxOf(paint::measureText), width, height)
        paint.alpha = (255 * hintAlpha).roundToInt()
        val line = paint.textSize * HINT_LINE
        HINT.forEachIndexed { i, s -> canvas.drawText(s, width / 2f, height / 2f + line * (i - (HINT.size - 1) / 2f), paint) }

        if (touching) {
            haloPaint.alpha = HALO_ALPHA
            canvas.drawCircle(touchX, touchY, HALO_RADIUS_DP * density, haloPaint)
        }
    }

    override fun onCheckIsTextEditor(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? = connect(outAttrs)

    private fun dynamicColor(resId: Int, fallback: Int): Int = runCatching { context.getColor(resId) }.getOrDefault(fallback)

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
        private const val HINT_REST_ALPHA = 0.24f
        private const val HINT_FADE_MS = 450L
        private const val PAD_INSET_DP = 12f
        private const val PAD_CORNER_DP = 20f
        private const val HALO_RADIUS_DP = 26f
        private const val HALO_ALPHA = 38

        /** What a screen reader says of the pad. */
        val SPOKEN = (listOf("Trackpad for the window on the monitor") + HINT).joinToString(". ")

        /** The hint's text size on a pad [width] by [height]: [size], at which its longest line is [wide], or as much of that as fits. */
        fun hintSize(size: Float, wide: Float, width: Int, height: Int): Float = size * minOf(1f, width * HINT_WIDTH / wide, height / (size * HINT_LINE * HINT.size))
    }
}
