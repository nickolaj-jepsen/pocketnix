package dev.nickolaj.pocketnix.gui

import android.content.ContextWrapper
import android.graphics.Bitmap
import android.widget.FrameLayout
import dev.nickolaj.pocketnix.coreui.PageFlags
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GuiPageTest {
    private val padding = CopyOnWriteArrayList<Int>()
    private val told = CopyOnWriteArrayList<PageFlags>()
    private val gui = FakeVideo()

    private val window = object : PageWindow {
        override val windowId = 4
        override val view = object : FrameLayout(ContextWrapper(null)) {
            override fun setPadding(left: Int, top: Int, right: Int, bottom: Int) {
                padding += bottom
            }
        }
        override val surface: WindowSurface? = null
        override fun flags(f: PageFlags) {
            told += f
        }
        override fun dismiss() {}
        override fun toplevelChanged() {}
        override fun settingsChanged() {}
        override fun cursor(name: String) {}
        override fun minimize() {}
        override fun fullscreen(on: Boolean) {}
    }
    private val page = GuiPage(gui, window, MutableStateFlow(null))

    @Test
    fun onlyATextInputInItsWindowKeepsTheKeyboard() {
        assertFalse(page.keepsKeyboard)
        gui.typingIn = 5
        assertFalse(page.keepsKeyboard)
        gui.typingIn = 4
        assertTrue(page.keepsKeyboard)
    }

    @Test
    fun theKeyboardsPartIsLeftFree() {
        page.covered(300)
        page.covered(300)
        page.covered(0)
        assertEquals(listOf(300, 0), padding)
    }

    @Test
    fun aReleasedPageLetsGoOnceAndHearsNothing() {
        page.flags(PageFlags(focused = true, visible = true, fullscreen = false))
        page.release()
        page.release()
        page.flags(PageFlags(focused = false, visible = false, fullscreen = false))
        assertEquals(1, gui.released)
        assertEquals(listOf(PageFlags(focused = true, visible = true, fullscreen = false)), told)
    }

    @Test
    fun aReleasedPageAnswersForItsStill() {
        val silent = object : GuiBackend by gui {
            override fun still(h: WindowHost, scale: Float, done: (Bitmap?) -> Unit) {}
        }
        val page = GuiPage(silent, window, MutableStateFlow(null))
        page.release()
        var answers = 0
        page.still(0.5f) { answers++ }
        assertEquals(1, answers)
    }
}
