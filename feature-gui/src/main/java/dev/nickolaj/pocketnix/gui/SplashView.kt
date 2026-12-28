package dev.nickolaj.pocketnix.gui

import android.R.color as system
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.feature.gui.R

/**
 * A launch's splash: the app's icon and name, what's happening, and the
 * ways out. Uses dark dynamic surface colours so it meets the dark system
 * splash cleanly while matching the Material 3 shell.
 */
@SuppressLint("ViewConstructor")
internal class SplashView(context: Context, onCancel: () -> Unit, onOpenApp: () -> Unit, onRetry: () -> Unit, onClose: () -> Unit) : LinearLayout(context) {
    private val surface = dynamicColor(system.system_surface_dark, Color.BLACK)
    private val iconTile = dynamicColor(system.system_surface_container_high_dark, Color.rgb(0x20, 0x20, 0x24))
    private val onSurface = dynamicColor(system.system_on_surface_dark, Color.WHITE)
    private val onSurfaceVariant = dynamicColor(system.system_on_surface_variant_dark, Color.argb(0xb0, 0xff, 0xff, 0xff))
    private val primary = dynamicColor(system.system_primary_dark, Color.WHITE)

    private val icon = ImageView(context)
    private val name = TextView(context)
    private val status = TextView(context)
    private val progress = ProgressBar(context)
    private val cancel = button(context.getString(android.R.string.cancel), onSurfaceVariant, onCancel)
    private val openApp = button("Open pocketnix", primary, onOpenApp)
    private val retry = button("Try again", primary, onRetry)
    private val close = button("Close", onSurfaceVariant, onClose)

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER
        setBackgroundColor(surface)
        val pad = dp(24)
        setPadding(pad, pad, pad, pad)

        val tile = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                setColor(iconTile)
                cornerRadius = dp(24).toFloat()
            }
            val inner = dp(68)
            addView(icon, FrameLayout.LayoutParams(inner, inner, Gravity.CENTER))
        }
        val tileSide = dp(96)
        addView(tile, LayoutParams(tileSide, tileSide))

        name.setTextColor(onSurface)
        name.textSize = 22f
        name.typeface = Typeface.create(Typeface.DEFAULT, 500, false)
        name.gravity = Gravity.CENTER
        addView(name, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(20) })

        status.setTextColor(onSurfaceVariant)
        status.textSize = 14f
        status.gravity = Gravity.CENTER
        addView(status, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })

        progress.indeterminateTintList = ColorStateList.valueOf(primary)
        addView(progress, LayoutParams(dp(32), dp(32)).apply { topMargin = dp(24) })

        // On a line of its own: a narrow screen has no room for it beside the others.
        addView(openApp, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(16) })
        val buttons = LinearLayout(context).apply {
            gravity = Gravity.CENTER
            addView(cancel)
            addView(retry)
            addView(close)
        }
        addView(buttons, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(16) })
        show(SplashStatus(""))
    }

    fun app(label: String, bitmap: Bitmap?) {
        name.text = label
        if (bitmap != null) icon.setImageBitmap(bitmap) else icon.setImageResource(R.drawable.ic_guest_app)
    }

    fun show(s: SplashStatus) {
        status.text = s.text
        progress.visibility = if (s.failed) GONE else VISIBLE
        cancel.visibility = if (s.failed) GONE else VISIBLE
        openApp.visibility = if (s.needsApp) VISIBLE else GONE
        retry.visibility = if (s.failed && s.canRetry) VISIBLE else GONE
        close.visibility = if (s.failed) VISIBLE else GONE
    }

    private fun button(text: String, color: Int, onClick: () -> Unit) = Button(context, null, android.R.attr.borderlessButtonStyle).apply {
        this.text = text
        isAllCaps = false
        setTextColor(color)
        setOnClickListener { guard("splash: $text") { onClick() } }
    }

    private fun dynamicColor(resId: Int, fallback: Int): Int = runCatching { context.getColor(resId) }.getOrDefault(fallback)

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
