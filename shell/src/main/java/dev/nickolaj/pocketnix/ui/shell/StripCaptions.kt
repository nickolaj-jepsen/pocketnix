package dev.nickolaj.pocketnix.ui.shell

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas as ComposeCanvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.core.graphics.withTranslation
import dev.nickolaj.pocketnix.core.WindowKind
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.WindowIcons
import dev.nickolaj.pocketnix.coreui.closeGlyph
import dev.nickolaj.pocketnix.coreui.gridGlyph
import dev.nickolaj.pocketnix.coreui.monitorGlyph
import dev.nickolaj.pocketnix.coreui.terminalGlyph
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Draws the name, the icon and the marks of a page over it in the overview. [redraw] is called when an icon has been read. Main thread only. */
internal class StripCaptions(private val context: Context, private val density: Float, private val iconsSource: WindowIcons, private val redraw: () -> Unit) {
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val image = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val square = RectF()
    private val glyphs = CanvasDrawScope()
    private val generic: Drawable? by lazy { iconsSource.fallbackDrawable() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** An app's icon as last read, and the catalog's revision it was read at. Null for one that has none, or until the first read. */
    private class Icon(var revision: Int? = null, var bitmap: Bitmap? = null)

    /** By host and app: two hosts' catalogs can be at the same revision. */
    private val icons = HashMap<Pair<String, String>, Icon>()

    /** Names [page], whose top edge is at [top], in at most [width]. */
    fun draw(canvas: Canvas, page: PageHolder, left: Float, top: Float, width: Float, color: Int, opacity: Float) {
        val alpha = (opacity * 255).roundToInt()
        val icon = ICON_DP * density
        val middle = top - (GAP_DP + HEIGHT_DP / 2f) * density
        square.set(left, middle - icon / 2, left + icon, middle + icon / 2)
        val key = page.key
        when (key?.kind) {
            null -> glyph(canvas, color, opacity) { gridGlyph(it) }
            WindowKind.TERMINAL, WindowKind.CONSOLE -> glyph(canvas, color, opacity) { terminalGlyph(it) }
            WindowKind.WINDOW, WindowKind.DESKTOP -> app(canvas, key.host, page.entry?.app.orEmpty(), alpha)
        }
        text.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, TEXT_SP, context.resources.displayMetrics)
        text.typeface = MEDIUM
        text.color = color
        text.alpha = alpha
        val from = icon + BESIDE_DP * density
        val marked = page.entry?.onMonitor == true
        val closable = page.entry?.close != null
        val closeRoom = if (closable) (CLOSE_ICON_DP + BESIDE_DP) * density else 0f
        val name = TextUtils.ellipsize(page.title, text, (width - closeRoom - if (marked) 2 * from else from).coerceAtLeast(0f), TextUtils.TruncateAt.END)
        canvas.drawText(name, 0, name.length, left + from, middle - (text.ascent() + text.descent()) / 2, text)
        if (marked) {
            square.offset(from + text.measureText(name, 0, name.length) + BESIDE_DP * density, 0f)
            glyph(canvas, color, opacity) { monitorGlyph(it) }
        }
        if (closable) {
            val closeSize = CLOSE_ICON_DP * density
            square.set(left + width - closeSize, middle - closeSize / 2, left + width, middle + closeSize / 2)
            glyph(canvas, color, opacity) { closeGlyph(it) }
        }
    }

    private fun glyph(canvas: Canvas, color: Int, opacity: Float, draw: DrawScope.(Color) -> Unit) {
        // A Canvas has a density of its own.
        val scale = Density(density)
        canvas.withTranslation(square.left, square.top) {
            glyphs.draw(scale, LayoutDirection.Ltr, ComposeCanvas(this), Size(square.width(), square.height())) { draw(Color(color).copy(alpha = opacity)) }
        }
    }

    private fun app(canvas: Canvas, host: String, app: String, alpha: Int) {
        val icon = icon(host, app)
        if (icon != null) {
            image.alpha = alpha
            canvas.drawBitmap(icon, null, square, image)
            return
        }
        generic?.let {
            it.setBounds(square.left.roundToInt(), square.top.roundToInt(), square.right.roundToInt(), square.bottom.roundToInt())
            it.alpha = alpha
            it.draw(canvas)
        }
    }

    private fun icon(host: String, app: String): Bitmap? {
        val icon = icons.getOrPut(host to app, ::Icon)
        val now = iconsSource.revision.value
        if (icon.revision == now) return icon.bitmap
        icon.revision = now
        scope.launch {
            val read = withContext(Dispatchers.IO) { guard("strip: an app's icon", null) { iconsSource.loadBitmap(app) } }
            if (icon.revision != now) return@launch
            icon.bitmap = read
            redraw()
        }
        // The old one meanwhile: each app that's opened makes a new revision.
        return icon.bitmap
    }

    /** Lets go of the icons, which are read again when they're drawn. */
    fun trim() = icons.clear()

    fun dispose() {
        scope.cancel()
        trim()
    }

    companion object {
        /** What a caption takes above its page. */
        const val ROOM_DP = 34
        private const val HEIGHT_DP = 28
        private const val GAP_DP = ROOM_DP - HEIGHT_DP
        private const val ICON_DP = 20
        private const val CLOSE_ICON_DP = 20
        private const val CLOSE_HIT_DP = 44
        private const val BESIDE_DP = 8
        private const val TEXT_SP = 14f
        private val MEDIUM: Typeface? by lazy { Typeface.create(Typeface.DEFAULT, 500, false) }

        /** Pure bounds for [closeHitRect], testable on JVM without android.graphics.RectF stubs. */
        data class CloseHit(val left: Float, val top: Float, val right: Float, val bottom: Float) {
            fun contains(x: Float, y: Float): Boolean = x in left..right && y in top..bottom
        }

        /** Touch target for the caption's close button of a card whose top edge is at [top], width [width]. */
        fun closeHitRect(left: Float, top: Float, width: Float, density: Float): CloseHit {
            val middle = top - (GAP_DP + HEIGHT_DP / 2f) * density
            val cx = left + width - CLOSE_ICON_DP * density / 2f
            val half = CLOSE_HIT_DP * density / 2f
            return CloseHit(cx - half, middle - half, cx + half, middle + half)
        }
    }
}
