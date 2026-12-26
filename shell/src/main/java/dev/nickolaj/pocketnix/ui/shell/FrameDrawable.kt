package dev.nickolaj.pocketnix.ui.shell

import android.R.color as system
import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import dev.nickolaj.pocketnix.core.guard
import kotlin.math.roundToInt

/** The colours the strip draws with, as ARGB. */
data class ShellColors(
    /** Behind and between the pages. */
    val backdrop: Int,
    val surface: Int,
    val onSurfaceVariant: Int,
    val outlineVariant: Int,
    val onSurface: Int = onSurfaceVariant,
    val errorContainer: Int = surface,
    val onErrorContainer: Int = onSurface
) {
    companion object {
        /** The phone's dynamic colours, light or dark as [context]'s configuration is. */
        fun of(context: Context): ShellColors = if (context.resources.configuration.isNightModeActive) {
            ShellColors(
                context.getColor(system.system_surface_container_dark),
                context.getColor(system.system_surface_dark),
                context.getColor(system.system_on_surface_variant_dark),
                context.getColor(system.system_outline_variant_dark),
                context.getColor(system.system_on_surface_dark),
                context.getColor(system.system_error_container_dark),
                context.getColor(system.system_on_error_container_dark)
            )
        } else {
            ShellColors(
                context.getColor(system.system_surface_container_light),
                context.getColor(system.system_surface_light),
                context.getColor(system.system_on_surface_variant_light),
                context.getColor(system.system_outline_variant_light),
                context.getColor(system.system_on_surface_light),
                context.getColor(system.system_error_container_light),
                context.getColor(system.system_on_error_container_light)
            )
        }
    }
}

/**
 * A page's border and rounded corners, drawn over it. The corners are painted, not clipped: a guest window's picture is on
 * layers under the app's own, which no clip of a view reaches.
 */
class FrameDrawable(private val density: Float, colors: ShellColors) : Drawable() {
    private val mask = Path()
    private val backdrop = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    var colors = colors
        set(v) {
            field = v
            invalidateSelf()
        }

    /** The strip's zoom, which the line's width makes up for. */
    var zoom = 1f
        set(v) {
            if (field == v) return
            field = v
            invalidateSelf()
        }

    /** The lowest pixels of the page, which the keyboard covers: the frame ends above them. */
    var covered = 0
        set(v) {
            if (field == v) return
            field = v
            invalidateSelf()
        }

    /** How far toward the close threshold the page has been lifted, in `0f..1f`. */
    var closeProgress = 0f
        set(v) {
            val clamped = v.coerceIn(0f, 1f)
            if (field == clamped) return
            field = clamped
            invalidateSelf()
        }

    /** The page is veiled, with a × on it. */
    var closing = false
        set(v) {
            if (field == v) return
            field = v
            invalidateSelf()
        }

    /** Off for a page with the whole screen. */
    var shown = true
        set(v) {
            if (field == v) return
            field = v
            invalidateSelf()
        }

    override fun draw(canvas: Canvas) = guard("strip: frame") {
        if (closing || closeProgress > 0f) veil(canvas)
        if (!shown) return@guard
        val b = bounds
        val margin = MARGIN_DP * density
        val corner = CORNER_DP * density
        val left = b.left + margin
        val top = b.top + margin
        val right = b.right - margin
        val bottom = b.bottom - covered - margin
        if (right <= left || bottom <= top) return@guard
        mask.rewind()
        mask.fillType = Path.FillType.EVEN_ODD
        // A pixel over the edge: scaled, the page would show through there.
        mask.addRect(b.left - 1f, b.top - 1f, b.right + 1f, b.bottom + 1f, Path.Direction.CW)
        mask.addRoundRect(left, top, right, bottom, corner, corner, Path.Direction.CW)
        backdrop.color = colors.backdrop
        canvas.drawPath(mask, backdrop)
        line.color = if (closing) colors.onErrorContainer else colors.outlineVariant
        line.strokeWidth = LINE_DP * density / zoom
        // Its inner side on the page's edge, with the corners concentric.
        val out = line.strokeWidth / 2
        canvas.drawRoundRect(left - out, top - out, right + out, bottom + out, corner + out, corner + out, line)
    }

    private fun veil(canvas: Canvas) {
        val progress = if (closing) 1f else closeProgress
        backdrop.color = if (closing) colors.errorContainer else colors.surface
        backdrop.alpha = (VEIL_ALPHA * progress).roundToInt()
        canvas.drawRect(bounds, backdrop)
        backdrop.alpha = 255
        if (!closing && progress < 0.25f) return
        val arm = CROSS_DP * density / zoom / 2 * (0.75f + 0.25f * progress)
        val x = bounds.exactCenterX()
        val y = bounds.exactCenterY()
        line.color = if (closing) colors.onErrorContainer else colors.onSurface
        line.alpha = (255 * ((progress - 0.25f) / 0.75f).coerceIn(0f, 1f)).roundToInt()
        line.strokeWidth = CROSS_LINE_DP * density / zoom
        canvas.drawLine(x - arm, y - arm, x + arm, y + arm, line)
        canvas.drawLine(x - arm, y + arm, x + arm, y - arm, line)
        line.alpha = 255
    }

    override fun setAlpha(alpha: Int) {}

    override fun setColorFilter(colorFilter: ColorFilter?) {}

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    companion object {
        /** Between a page's place in the strip and what it shows. */
        const val MARGIN_DP = 4

        /** Material 3's Large corner. */
        const val CORNER_DP = 16
        private const val LINE_DP = 1
        private const val VEIL_ALPHA = 196
        private const val CROSS_DP = 32
        private const val CROSS_LINE_DP = 3
    }
}
