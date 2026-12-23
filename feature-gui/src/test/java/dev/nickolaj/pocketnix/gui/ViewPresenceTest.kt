package dev.nickolaj.pocketnix.gui

import dev.nickolaj.pocketnix.coreui.PageFlags
import org.junit.Assert.assertEquals
import org.junit.Test

class ViewPresenceTest {
    private fun flags(focused: Boolean, visible: Boolean, fullscreen: Boolean = false) = WindowSurface.Flags(focused, visible, maximized = true, fullscreen)

    @Test
    fun aTabsWindowShowsWhileAttached() {
        assertEquals(flags(focused = true, visible = true), ViewPresence.windowFlags(null, attached = true, windowFocus = true))
        assertEquals(flags(focused = false, visible = true), ViewPresence.windowFlags(null, attached = true, windowFocus = false))
        assertEquals(flags(focused = false, visible = false), ViewPresence.windowFlags(null, attached = false, windowFocus = true))
    }

    @Test
    fun aPageGoesByWhatTheStripSays() {
        assertEquals(flags(focused = false, visible = false), ViewPresence.windowFlags(PageFlags(), attached = true, windowFocus = true))
        assertEquals(flags(focused = false, visible = true), ViewPresence.windowFlags(PageFlags(visible = true), attached = true, windowFocus = true))
        assertEquals(
            flags(focused = true, visible = true, fullscreen = true),
            ViewPresence.windowFlags(PageFlags(focused = true, visible = true, fullscreen = true), attached = true, windowFocus = true)
        )
    }

    @Test
    fun aFocusedPageHasNoFocusBehindAnotherAndroidWindow() {
        assertEquals(flags(focused = false, visible = true), ViewPresence.windowFlags(PageFlags(focused = true, visible = true), attached = true, windowFocus = false))
    }
}
