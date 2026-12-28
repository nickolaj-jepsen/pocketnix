package dev.nickolaj.pocketnix.terminal.ghostty

import android.annotation.SuppressLint
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.PopupWindow
import dev.nickolaj.pocketnix.feature.terminal.R
import dev.nickolaj.pocketnix.terminal.TerminalSurface
import kotlin.math.roundToInt

/**
 * The selection a long press starts in a [GhosttyView]: its two handles and its
 * toolbar, as the Termux view's. The terminal holds the cells, so they follow the
 * text as it scrolls; this shows them.
 */
internal class GhosttySelection(private val view: GhosttyView, private val client: TerminalSurface.Client) {
    var active = false
        private set

    private var actionMode: ActionMode? = null

    /** Where in the view the toolbar was last placed. */
    private var toolbarAt: Rect? = null
    private val first = Handle(android.R.attr.textSelectHandleLeft, 3f / 4)
    private val last = Handle(android.R.attr.textSelectHandleRight, 1f / 4)

    /** Starts one over the word at the viewport's cell. */
    fun startWord(row: Int, column: Int) {
        val model = view.model ?: return
        if (!model.selectWord(row, column)) return
        active = true
        showToolbar()
        view.invalidate()
    }

    /** Ends it, if it's on. */
    fun stop() {
        if (!active) return
        active = false
        first.hide()
        last.hide()
        view.removeCallbacks(showToolbarAgain)
        actionMode?.finish()
        actionMode = null
        toolbarAt = null
        view.model?.clearSelection()
        view.invalidate()
    }

    /** Takes the terminal's selection, shown or not, to [TerminalSurface.Client.copy] and ends it; answers the text, null for none. */
    fun copy(): String? {
        val text = view.model?.selectionText()
        text?.let(client::copy)
        stop()
        view.model?.clearSelection()
        return text
    }

    /** Places the handles and the toolbar after a draw, or ends a selection the terminal has dropped: its text went, or scrolled away. */
    fun render(grid: GhosttyGrid) {
        if (!active) return
        val cells = grid.selection
        if (cells == null) {
            stop()
            return
        }
        first.moveTo(view.pointX(cells.startColumn), view.pointY(cells.startRow + 1))
        last.moveTo(view.pointX(cells.endColumn + 1), view.pointY(cells.endRow + 1))
        // Only when they moved: a busy terminal draws all the time, and each call restarts the toolbar's own wait to show.
        val now = contentRect(cells)
        if (now != toolbarAt) {
            toolbarAt = now
            actionMode?.invalidateContentRect()
        }
    }

    /** Hides the toolbar while a finger moves, as the Termux view does, and brings it back after. */
    fun touched(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                view.removeCallbacks(showToolbarAgain)
                actionMode?.hide(-1)
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> view.postDelayed(showToolbarAgain, ViewConfiguration.getDoubleTapTimeout().toLong())
        }
    }

    private val showToolbarAgain = Runnable { actionMode?.hide(0) }

    private fun dragged(handle: Handle, x: Int, y: Int) {
        val model = view.model ?: return
        val grid = view.grid
        val cells = grid.selection ?: return
        val firstRow = -(grid.scrollTotal - grid.rows)
        val row = view.rowAtHandle(y).coerceIn(firstRow, grid.rows - 1)
        val column = view.columnAt(x.toFloat()).coerceIn(0, grid.columns - 1)
        val moved = if (handle === first) {
            val startRow = minOf(row, cells.endRow)
            val startColumn = if (startRow == cells.endRow) minOf(column, cells.endColumn) else column
            cells.copy(startRow = startRow, startColumn = startColumn)
        } else {
            val endRow = maxOf(row, cells.startRow)
            val endColumn = if (endRow == cells.startRow) maxOf(column, cells.startColumn) else column
            cells.copy(endRow = endRow, endColumn = endColumn)
        }
        // A handle at the view's edge scrolls on, into the scrollback.
        val movedRow = if (handle === first) moved.startRow else moved.endRow
        if (movedRow <= grid.topRow) {
            model.scroll(-1)
        } else if (movedRow >= grid.topRow + grid.rows) {
            model.scroll(1)
        }
        model.select(moved.startRow, moved.startColumn, moved.endRow, moved.endColumn)
        view.invalidate()
    }

    private fun showToolbar() {
        actionMode = view.startActionMode(
            object : ActionMode.Callback2() {
                override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                    val show = MenuItem.SHOW_AS_ACTION_IF_ROOM or MenuItem.SHOW_AS_ACTION_WITH_TEXT
                    val clipboard = view.context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager?
                    menu.add(Menu.NONE, ACTION_COPY, Menu.NONE, android.R.string.copy).setShowAsAction(show)
                    menu.add(Menu.NONE, ACTION_PASTE, Menu.NONE, android.R.string.paste).setEnabled(clipboard?.hasPrimaryClip() == true).setShowAsAction(show)
                    menu.add(Menu.NONE, ACTION_SHARE, Menu.NONE, R.string.selection_share).setShowAsAction(show)
                    menu.add(Menu.NONE, ACTION_MORE, Menu.NONE, R.string.selection_more).setShowAsAction(show)
                    return true
                }

                override fun onPrepareActionMode(mode: ActionMode, menu: Menu) = false

                override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                    if (!active) return true
                    when (item.itemId) {
                        ACTION_COPY -> copy()

                        ACTION_PASTE -> {
                            stop()
                            client.pasteRequested()
                        }

                        ACTION_SHARE -> {
                            val text = view.model?.selectionText()
                            stop()
                            text?.let(client::share)
                        }

                        ACTION_MORE -> more()
                    }
                    return true
                }

                override fun onDestroyActionMode(mode: ActionMode) = Unit

                override fun onGetContentRect(mode: ActionMode, v: View, outRect: Rect) {
                    outRect.set(contentRect(view.grid.selection ?: return))
                }
            },
            ActionMode.TYPE_FLOATING
        )
    }

    /** What of the view the toolbar keeps clear of. */
    private fun contentRect(cells: SelectedCells): Rect {
        val x1 = view.pointX(cells.startColumn)
        val x2 = view.pointX(cells.endColumn)
        val top = (view.pointY(cells.startRow - 1) + first.height).coerceAtMost(view.height)
        val bottom = (view.pointY(cells.endRow + 1) + first.height).coerceAtMost(view.height)
        return Rect(minOf(x1, x2), top, maxOf(x1, x2), bottom)
    }

    private fun more() {
        val cells = view.grid.selection
        // Under the selection's last row, at its first column; stopped first, or its handles stay over the menu.
        val x = (cells?.startColumn ?: 0) * view.fontWidth
        val y = view.pointY((cells?.endRow ?: 0) + 1).toFloat()
        stop()
        client.onContextMenu(x, y)
    }

    /** One draggable end of the selection, in a window of its own so it can stick out of the view. */
    @SuppressLint("ViewConstructor")
    private inner class Handle(themeAttribute: Int, hotspot: Float) : View(view.context) {
        private val drawable: Drawable? = view.context.obtainStyledAttributes(intArrayOf(themeAttribute)).run { getDrawable(0).also { recycle() } }
        private val handleWidth = drawable?.intrinsicWidth ?: 0
        private val handleHeight = drawable?.intrinsicHeight ?: 0
        private val hotspotX = handleWidth * hotspot
        private val touchOffsetY = -handleHeight * 0.3f
        private var popup: PopupWindow? = null
        private var pointX = 0
        private var pointY = 0
        private var touchToWindowX = 0f
        private var touchToWindowY = 0f
        private var dragging = false

        private fun viewOrigin() = IntArray(2).also(view::getLocationInWindow)

        /** Puts its hotspot at view-relative pixels, or hides it if they're off the view, unless it's being dragged. */
        fun moveTo(x: Int, y: Int) {
            pointX = (x - hotspotX).toInt()
            pointY = y
            if (!dragging && (x !in 0..view.width || y !in 0..view.height)) {
                hide()
                return
            }
            val origin = viewOrigin()
            val shown = popup
            if (shown != null) {
                shown.update(origin[0] + pointX, origin[1] + pointY, handleWidth, handleHeight)
            } else {
                popup = PopupWindow(view.context, null, android.R.attr.textSelectHandleWindowStyle).apply {
                    isSplitTouchEnabled = true
                    isClippingEnabled = false
                    width = ViewGroup.LayoutParams.WRAP_CONTENT
                    height = ViewGroup.LayoutParams.WRAP_CONTENT
                    setBackgroundDrawable(null)
                    animationStyle = 0
                    windowLayoutType = WindowManager.LayoutParams.TYPE_APPLICATION_SUB_PANEL
                    enterTransition = null
                    exitTransition = null
                    contentView = this@Handle
                    showAtLocation(view, 0, origin[0] + pointX, origin[1] + pointY)
                }
            }
        }

        fun hide() {
            dragging = false
            popup?.dismiss()
            (parent as? ViewGroup)?.removeView(this)
            popup = null
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) = setMeasuredDimension(handleWidth, handleHeight)

        override fun onDraw(canvas: Canvas) {
            drawable?.run {
                setBounds(0, 0, handleWidth, handleHeight)
                draw(canvas)
            }
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            touched(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    touchToWindowX = event.rawX - pointX
                    touchToWindowY = event.rawY - pointY
                    dragging = true
                }

                MotionEvent.ACTION_MOVE -> dragged(this, (event.rawX - touchToWindowX + hotspotX).roundToInt(), (event.rawY - touchToWindowY + touchOffsetY).roundToInt())

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> dragging = false
            }
            return true
        }
    }

    private companion object {
        const val ACTION_COPY = 1
        const val ACTION_PASTE = 2
        const val ACTION_SHARE = 3
        const val ACTION_MORE = 4
    }
}
