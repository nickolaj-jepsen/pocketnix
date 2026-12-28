package dev.nickolaj.pocketnix.terminal

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.MenuAction
import dev.nickolaj.pocketnix.coreui.PageFlags
import dev.nickolaj.pocketnix.coreui.PageHost
import dev.nickolaj.pocketnix.coreui.PageView
import dev.nickolaj.pocketnix.coreui.PagedMenu
import dev.nickolaj.pocketnix.coreui.PocketnixTheme
import dev.nickolaj.pocketnix.coreui.toAction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Tab [tab] as a page of the shell's strip, in a view of its own. It stays the tab's over a reopen. A tab that another
 * view took comes back once this page shows or has the focus.
 */
internal class TerminalPage(
    private val context: Context,
    private val host: PageHost,
    /** The [Tab.id]. */
    val tab: Int,
    private val terminal: TerminalFeature,
    private val screen: TerminalPages,
    private val settings: TerminalSettings,
    private val actions: TerminalActions,
    scope: CoroutineScope,
    density: Float,
    private val post: (View, () -> Unit) -> Unit
) : PageView {
    private val jobs = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
    val controller = TerminalController(context, terminal.tabs, settings, screen.modifiers, density)
    private val root = Root(context)

    /** See [TerminalPages.draft]. */
    val draft = screen.draft(tab)

    private val gapBelow = (GAP_Y_DP * density).toInt()

    /** Where the terminal is in [view]: clear of the frame's border and rounded corners. */
    val place = FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT).apply {
        leftMargin = (GAP_X_DP * density).toInt()
        rightMargin = leftMargin
        topMargin = gapBelow
        bottomMargin = gapBelow
    }
    private var flags = PageFlags()
    private var menu: ContextMenu? = null
    private val footHeight = (FOOT_DP * density).toInt()
    private val leastHeight = (LEAST_HEIGHT_DP * density).toInt()
    private var foot: Foot? = null
    private var covered = 0
    private var above = 0

    /** Whether the row that says what ended the terminal is below its text. */
    val footShows: Boolean get() = foot?.by != null
    private var drawn = false
    private var picturing = false
    private var released = false

    override val view: View get() = root
    override val keys = screen.keys(controller)
    override val footer: @Composable () -> Unit = { screen.Footer(controller, draft) }
    override val keepsKeyboard get() = true

    init {
        controller.onOpenLink = actions::open
        controller.onContextMenu = { x, y -> guard("the terminal's menu") { openMenu(x.toInt(), y.toInt()) } }
        controller.onShare = actions::shareSelection
        controller.onReopen = { id -> guard("reopening the terminal") { screen.reopen(id) } }
        controller.onDrawn = ::onDrawn
        controller.takesKeyboard = draft.place::takesKeyboard
        // So that the terminal's colour fills the gap around it too: see [TerminalController.create].
        root.clipChildren = false
        root.addView(controller.create(), place)
        // Before the tab, whose size in cells they decide.
        controller.setTypeface(terminal.typeface.value)
        showTab()
        follow(terminal.typeface, "font") { controller.setTypeface(it) }
        follow(terminal.themeRevision, "colours") {
            // It shows around the terminal, and below it while the keyboard goes away.
            root.setBackgroundColor(terminal.background)
            controller.redraw()
        }
        follow(settings.textSizeFlow, "text size") { controller.setTextSize(it) }
        follow(settings.keepScreenOnFlow, "screen") { keepScreenOn() }
        // Not a tab another view took, which would then lose it to a page nobody sees.
        follow(terminal.tabs.tabs, "tab") { if (controller.model != null) showTab() }
        follow(terminal.tabs.tabs, "end") { showEnd() }
        follow(terminal.tabs.revision, "end") { showEnd() }
    }

    private fun <T> follow(flow: StateFlow<T>, what: String, action: (T) -> Unit) {
        jobs.launch { flow.collect { guard("the terminal page's $what") { action(it) } } }
    }

    private fun current(): Tab? = terminal.tabs.all().firstOrNull { it.id == tab }

    private fun showTab() {
        val tab = current() ?: return
        // Each show scrolls to the bottom.
        if (controller.model !== tab.model) controller.show(tab)
    }

    private fun keepScreenOn() {
        controller.keepScreenOn = flags.visible && settings.keepScreenOn
    }

    private fun onDrawn() {
        if (drawn || picturing) return
        drawn = true
        // Out of the draw, where the strip couldn't change its views.
        post(root) { if (!released) guard("the terminal page's first picture") { host.drawn() } }
    }

    override fun flags(f: PageFlags) = guard("the terminal page's flags") {
        if (released) return@guard
        val old = flags
        flags = f
        controller.visible = f.visible
        controller.active = f.focused
        keepScreenOn()
        if (f.visible || f.focused) showTab()
        if (f.focused && !old.focused) {
            terminal.tabs.focusChanged(tab)
            screen.pageFocused(this)
            controller.focus()
        } else if (!f.focused && old.focused) {
            if (terminal.tabs.focused.value == tab) terminal.tabs.focusChanged(null)
            screen.pageUnfocused(this)
            // Both are in windows of their own, which would stay over whatever comes in front.
            controller.clearSelection()
            menu?.dismiss()
        }
    }

    override fun covered(px: Int) = guard("the terminal page's height") {
        covered = px.coerceAtLeast(0)
        arrange()
    }

    override fun coveredAbove(px: Int) = guard("the terminal page's top") {
        above = px.coerceAtLeast(0)
        arrange()
    }

    /** The [place]'s top margin in a page [height] pixels high, 0 for one not laid out yet. */
    private fun top(height: Int) = gapBelow + if (height == 0) above else roomAbove(above, height - gapBelow - place.bottomMargin, leastHeight)

    // Each on its own: a view that is given its place anew asks for a layout.
    private fun arrange() {
        if (released) return
        foot?.let {
            if (it.place.bottomMargin != covered) {
                it.place.bottomMargin = covered
                it.view.layoutParams = it.place
            }
        }
        val bottom = covered + gapBelow + if (footShows) footHeight else 0
        val top = place.topMargin
        val moved = place.bottomMargin != bottom
        place.bottomMargin = bottom
        place.topMargin = top(root.height)
        if (moved || place.topMargin != top) controller.view?.layoutParams = place
    }

    private fun showEnd() {
        // A full-screen program's screen has no scrollback: what it would give up for the row is lost.
        val by = current()?.takeIf { it.over && !it.model.alternateScreen }?.let { it.session?.endedBy ?: PtyEnd.ENDED }
        if (by == foot?.by) return
        val f = foot ?: Foot(context).also {
            foot = it
            root.addView(it.view, it.place)
        }
        f.by = by
        arrange()
    }

    override fun still(scale: Float, done: (Bitmap?) -> Unit) {
        val picture = guard("the terminal page's picture", null) { picture(scale) }
        guard("the terminal page's picture") { done(picture) }
    }

    private fun picture(scale: Float): Bitmap? {
        val width = (root.width * scale).toInt()
        val height = (root.height * scale).toInt()
        if (controller.model == null || width <= 0 || height <= 0) return null
        val picture = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        picturing = true
        try {
            root.draw(Canvas(picture).apply { scale(scale, scale) })
        } finally {
            picturing = false
        }
        return picture
    }

    override fun toggleKeyboard() = guard("the terminal page's keyboard") { controller.toggleKeyboard() }

    override fun showKeyboard() = guard("the terminal page's keyboard") { controller.showKeyboard() }

    override fun endSelection(): Boolean = guard("ending the selection", false) { controller.clearSelection() }

    override fun release() {
        if (released) return
        released = true
        jobs.cancel()
        guard("releasing the terminal page") {
            menu?.dismiss()
            screen.pageReleased(this)
        }
        guard("releasing the terminal") { controller.release() }
    }

    private fun openMenu(x: Int, y: Int) {
        if (released) return
        val m = menu ?: ContextMenu(context).also {
            menu = it
            root.addView(it.view, it.place)
        }
        m.open(x, y)
    }

    /** Hands the terminal what begins beside it, in the gap. */
    private inner class Root(context: Context) : FrameLayout(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            place.topMargin = top(MeasureSpec.getSize(heightMeasureSpec))
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }

        // From here into the terminal, for the whole of a touch.
        private var dx = 0f
        private var dy = 0f

        private fun aim(e: MotionEvent, terminal: View) {
            dx = e.x.coerceIn(terminal.left.toFloat(), maxOf(terminal.left, terminal.right - 1).toFloat()) - e.x - terminal.left
            dy = e.y.coerceIn(terminal.top.toFloat(), maxOf(terminal.top, terminal.bottom - 1).toFloat()) - e.y - terminal.top
        }

        // What lies lower is under the bar, whose keys a touch may have missed.
        private fun beside(e: MotionEvent, terminal: View) = e.y < terminal.bottom + gapBelow

        private fun moved(e: MotionEvent, hand: (MotionEvent) -> Boolean): Boolean {
            val copy = MotionEvent.obtain(e)
            copy.offsetLocation(dx, dy)
            return hand(copy).also { copy.recycle() }
        }

        // What it does with a click is the terminal's.
        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            val terminal = controller.view ?: return false
            if (e.actionMasked == MotionEvent.ACTION_DOWN) {
                if (!beside(e, terminal)) return false
                aim(e, terminal)
            }
            return moved(e, terminal::dispatchTouchEvent)
        }

        override fun onGenericMotionEvent(e: MotionEvent): Boolean {
            val terminal = controller.view?.takeIf { beside(e, it) } ?: return false
            aim(e, terminal)
            return moved(e, terminal::dispatchGenericMotionEvent)
        }
    }

    /** The row under a terminal that is over, which gives up its room for it: no text is hidden. */
    private inner class Foot(context: Context) {
        val place = FrameLayout.LayoutParams(MATCH_PARENT, footHeight, Gravity.BOTTOM)
        val view = ComposeView(context)

        private var said by mutableStateOf<String?>(null)

        /** [TabSession.endedBy]; null takes the row away. */
        var by: String?
            get() = said
            set(value) {
                said = value
                view.visibility = if (value == null) View.GONE else View.VISIBLE
            }

        init {
            view.setContent { said?.let { PocketnixTheme { screen.EndedRow(tab, it) } } }
        }
    }

    /** Drops from a point in the terminal, where its [view] is. */
    private inner class ContextMenu(context: Context) {
        private var open by mutableStateOf(false)
        val place = FrameLayout.LayoutParams(1, 1)
        val view = ComposeView(context).apply {
            setContent {
                PocketnixTheme {
                    Box { PagedMenu(open, onDismiss = ::dismiss, items = ::items) }
                }
            }
        }

        // Built during composition.
        private fun items(): List<MenuAction> = guard("building the terminal's menu", emptyList()) {
            val tab = current() ?: return@guard emptyList()
            terminal.contextEntries(tab, actions, controller::jumpToPrompt.takeIf { controller.jumpsToPrompts }).map { it.toAction() }
        }

        fun open(x: Int, y: Int) {
            place.leftMargin = this@TerminalPage.place.leftMargin + x
            place.topMargin = this@TerminalPage.place.topMargin + y
            view.layoutParams = place
            open = true
        }

        fun dismiss() = guard("closing the terminal's menu") {
            open = false
        }
    }

    private companion object {
        // Together they keep the first cell out of the corner's arc (`FrameDrawable.CORNER_DP`).
        const val GAP_X_DP = 6
        const val GAP_Y_DP = 4
        const val FOOT_DP = 48

        /** A few lines, as over a keyboard on a phone held sideways. */
        const val LEAST_HEIGHT_DP = 120
    }
}

/**
 * What a terminal [height] pixels high gives up for the banners that cover [above] of it: nothing where fewer than [least]
 * would remain, as a line under a banner is better than none.
 */
internal fun roomAbove(above: Int, height: Int, least: Int): Int = if (height - above < least) 0 else above
