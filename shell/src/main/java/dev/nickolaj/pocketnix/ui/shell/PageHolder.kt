package dev.nickolaj.pocketnix.ui.shell

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.core.view.accessibility.AccessibilityViewCommand
import dev.nickolaj.pocketnix.core.FeatureContent
import dev.nickolaj.pocketnix.core.WindowEntry
import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.PageFlags
import dev.nickolaj.pocketnix.coreui.PageHost
import dev.nickolaj.pocketnix.coreui.PageView
import dev.nickolaj.pocketnix.coreui.ShellPage

/** A page's place in the strip: its live view while it has one, what covers that, and the frame. The strip moves and scales it. */
@SuppressLint("ViewConstructor")
internal class PageHolder(
    private val activity: Context,
    /** Null for the launcher, which is always live. */
    val key: WindowKey?,
    private val density: Float,
    private var colors: ShellColors,
    private val owner: Owner,
    private val launcher: View? = null
) : FrameLayout(activity) {
    interface Owner {
        /** A page has its first picture, or is gone. */
        fun changed()

        fun still(key: WindowKey): Bitmap?

        fun keep(key: WindowKey, still: Bitmap)

        fun fullscreen(key: WindowKey, on: Boolean)

        fun picked(page: PageHolder)

        fun close(page: PageHolder)
    }

    /** How the view focus and a screen reader get at the page: not at all, as it is, or as one thing to pick. */
    enum class Reach { HIDDEN, PAGE, CARD }

    private val life = PageLife()
    private val frame = FrameDrawable(density, colors)
    private var told: PageFlags? = null

    // Of a window: what stands over the live view.
    private val cover: ImageView?
    private val card: TextView?

    var page: PageView? = null
        private set

    val live: Boolean get() = launcher != null || life.live
    val drawn: Boolean get() = launcher != null || life.drawn
    val leaving: Boolean get() = life.leaving

    /** The last [flags] gave it the focus. */
    val focused: Boolean get() = told?.focused == true

    /** Its page couldn't be made. The strip clears it once the page isn't wanted, so it's tried again then. */
    var failed = false

    // Outlasts a moment without an entry, as the live view does.
    private var content: FeatureContent? = null

    var entry: WindowEntry? = null
        set(v) {
            field = v
            if (v != null) content = v.page
            card?.text = title
            if (reach == Reach.CARD) applyReach()
        }

    /** Whether [next] has another page than what this shows now. */
    fun hasOther(next: WindowEntry?): Boolean = next != null && content != null && next.page !== content

    /** How far it is from its place in the overview, in pixels, up being negative. Set by [lift]. */
    var lifted = 0f
        private set

    /** Let go of now, it's asked to close: it says so. */
    var closing
        get() = frame.closing
        set(v) {
            frame.closing = v
        }
    private var lifting: ValueAnimator? = null
    private var thrown: (() -> Unit)? = null
    private val away = Runnable { guard("strip: a page thrown out") { ask() } }
    private val comeBack = Runnable { guard("strip: a page comes back") { putBack() } }

    /** [lifted] has changed. */
    var onLifted: () -> Unit = {}

    val title: String get() = if (launcher != null) LAUNCHER_TITLE else pageTitle(entry)

    /** What a screen reader says of its card. */
    val spoken: String get() = if (entry?.onMonitor == true) "$title, on the monitor" else title

    /** It has the whole of its place, with no margin or frame. Lays the page out again. */
    var full = false
        set(v) {
            if (field == v) return
            field = v
            frame.shown = !v
            pad()
        }

    /** The lowest pixels that the keyboard and what stands on it cover. */
    var covered = 0
        set(v) {
            if (field == v) return
            field = v
            frame.covered = v
            launcher?.layoutParams = fill().apply { bottomMargin = v }
            page?.let { p -> guard("strip: covered") { p.covered(v) } }
        }

    var reach: Reach? = null
        set(v) {
            if (field == v) return
            field = v
            applyReach()
        }

    init {
        foreground = frame
        defaultFocusHighlightEnabled = false
        pad()
        if (launcher != null) {
            cover = null
            card = null
            addView(launcher, fill())
        } else {
            cover = ImageView(activity).apply { scaleType = ImageView.ScaleType.FIT_START }
            card = TextView(activity).apply {
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, CARD_TEXT_SP)
            }
            addView(cover, fill())
            addView(card, fill())
        }
        paint(colors)
        refresh()
    }

    private fun fill() = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)

    private fun pad() {
        val m = if (full) 0 else (FrameDrawable.MARGIN_DP * density).toInt()
        setPadding(m, m, m, m)
    }

    fun paint(c: ShellColors) {
        colors = c
        frame.colors = c
        cover?.setBackgroundColor(c.surface)
        card?.setBackgroundColor(c.surface)
        card?.setTextColor(c.onSurfaceVariant)
    }

    /** A finger holds it [by] pixels from its place. */
    fun lift(by: Float) {
        stopLift()
        lifted = by
        onLifted()
    }

    /** Takes it from under the finger back to its place. */
    fun putBack() {
        // One thrown out just now is still to close.
        ask()
        stopLift()
        closing = false
        if (lifted != 0f) glide(0f)
    }

    /**
     * Takes it [to] out of sight and then calls [close]: a window that closes at once takes its picture along. It comes back
     * if it's still there after a while, as a window may ask first, or refuse. A [lift] before [close] calls it off.
     */
    fun flyOff(to: Float, close: () -> Unit) {
        stopLift()
        glide(to)
        thrown = close
        postDelayed(away, GLIDE_MS)
        postDelayed(comeBack, GLIDE_MS + REFUSED_MS)
    }

    private fun ask() {
        val close = thrown ?: return
        thrown = null
        close()
    }

    private fun glide(to: Float) {
        lifting = ValueAnimator.ofFloat(lifted, to).apply {
            duration = GLIDE_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                lifted = it.animatedValue as Float
                onLifted()
            }
            start()
        }
    }

    /** Leaves it where it is. */
    fun stopLift() {
        removeCallbacks(away)
        removeCallbacks(comeBack)
        thrown = null
        lifting?.cancel()
        lifting = null
    }

    fun zoom(zoom: Float) {
        frame.zoom = zoom
    }

    /** Shows the cover [PageLife] asks for, from the stills there are. Drops one that's gone from them. */
    fun refresh() {
        val k = key ?: return
        // A page may have recycled its own picture, and drawing one of those throws.
        val still = owner.still(k)?.takeUnless { it.isRecycled }
        val shows = life.cover(still != null)
        cover?.setImageBitmap(still.takeIf { shows == Cover.STILL })
        cover?.visibility = if (shows == Cover.STILL) VISIBLE else GONE
        card?.visibility = if (shows == Cover.CARD) VISIBLE else GONE
    }

    private inner class Host(private val key: WindowKey, private val generation: Int) : PageHost {
        override fun drawn() = guard("strip: first picture") {
            if (!life.drew(generation)) return@guard
            refresh()
            arm()
            owner.changed()
        }

        override fun fullscreen(on: Boolean) = guard("strip: full screen") {
            if (life.live && generation == life.generation) owner.fullscreen(key, on)
        }
    }

    /** Makes the page's live view, under a cover until it draws. */
    fun open() {
        val k = key ?: return
        val content = entry?.page as? ShellPage ?: return
        if (life.live) return
        val generation = life.open()
        told = null
        var made: PageView? = null
        val ok = guard("strip: opening a page", false) {
            val p = content.open(activity, Host(k, generation)).also { made = it }
            (p.view.parent as? ViewGroup)?.removeView(p.view)
            addView(p.view, 0, fill())
            p.covered(covered)
            true
        }
        page = made
        if (!ok) failed = true
        // Its window can go while the page is made, and there's nobody to let go of it later.
        if (!ok || generation != life.generation) return drop()
        applyReach()
        refresh()
    }

    fun flags(f: PageFlags) {
        if (f == told) return
        told = f
        page?.let { p -> guard("strip: flags") { p.flags(f) } }
        arm()
    }

    private val lift = Runnable { guard("strip: cover") { if (life.timedOut()) refresh() } }

    // A page draws only while it's visible, so only that time counts.
    private fun arm() {
        removeCallbacks(lift)
        if (life.waiting && told?.visible == true) postDelayed(lift, COVER_TIMEOUT_MS)
    }

    /** Takes a still and then lets the live view go, unless [stay] comes before. */
    fun leave() {
        val p = page ?: return
        val k = key ?: return
        if (life.leaving) return
        if (!life.drawn) {
            drop()
            return owner.changed()
        }
        val generation = life.generation
        val token = life.leave()
        val letGo = Runnable {
            guard("strip: letting a page go") {
                if (!life.left(token)) return@guard
                drop()
                owner.changed()
            }
        }
        postDelayed(letGo, STILL_TIMEOUT_MS)
        guard("strip: still") {
            p.still(STILL_SCALE) { still ->
                guard("strip: keeping a still") { if (still != null && generation == life.generation) owner.keep(k, still) }
                removeCallbacks(letGo)
                letGo.run()
            }
        }
    }

    fun stay() = life.stay()

    /** Lets the live view go at once. */
    fun drop() {
        val p = page
        page = null
        told = null
        life.close()
        arm()
        refresh()
        if (p == null) return
        guard("strip: removing a page") { removeView(p.view) }
        guard("strip: releasing a page") { p.release() }
    }

    private fun applyReach() {
        val r = reach ?: return
        val asCard = r == Reach.CARD
        // Only the page in front may take the view focus, whatever another one tries.
        descendantFocusability = if (r == Reach.PAGE) FOCUS_AFTER_DESCENDANTS else FOCUS_BLOCK_DESCENDANTS
        importantForAccessibility = when (r) {
            Reach.HIDDEN -> IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            Reach.PAGE -> IMPORTANT_FOR_ACCESSIBILITY_AUTO
            Reach.CARD -> IMPORTANT_FOR_ACCESSIBILITY_YES
        }
        (launcher ?: page?.view)?.importantForAccessibility = if (asCard) IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else IMPORTANT_FOR_ACCESSIBILITY_AUTO
        card?.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        contentDescription = if (asCard) spoken else null
        // The strip takes the touches in the overview: these are the screen reader's.
        setOnClickListener(if (asCard) OnClickListener { guard("strip: picking a page") { owner.picked(this) } } else null)
        isClickable = asCard
        val close = AccessibilityViewCommand { _, _ -> guard("strip: closing a page", false) { owner.close(this).let { true } } }
        val closes = asCard && entry?.close != null
        ViewCompat.replaceAccessibilityAction(this, AccessibilityActionCompat.ACTION_DISMISS, if (closes) "Close" else null, close.takeIf { closes })
    }

    companion object {
        const val LAUNCHER_TITLE = "Launcher"
        const val COVER_TIMEOUT_MS = 2_000L
        private const val GLIDE_MS = 200L

        /** How long a window may take to close before its page comes back. */
        private const val REFUSED_MS = 1_000L

        /** How long a page may take over its still, while it keeps what it holds. */
        const val STILL_TIMEOUT_MS = 500L
        private const val CARD_TEXT_SP = 20f
    }
}
