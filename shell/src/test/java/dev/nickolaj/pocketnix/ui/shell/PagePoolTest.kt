package dev.nickolaj.pocketnix.ui.shell

import android.graphics.Bitmap
import android.view.View
import dev.nickolaj.pocketnix.core.FakeContext
import dev.nickolaj.pocketnix.core.Origin
import dev.nickolaj.pocketnix.core.WindowEntry
import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.WindowKind
import dev.nickolaj.pocketnix.coreui.ShellPage
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/** The stills over the windows' lists; what [StripView] makes of the pages is [StripViewTest]'s. */
class PagePoolTest {
    private val context = FakeContext(File("."))
    private val key = WindowKey("phone", WindowKind.WINDOW, "a")
    private val stills = StillCache<WindowKey, Bitmap>()
    private val pool = PagePool(context, View(context), 1f, ShellColors(0, 0, 0, 0), {}, {}, {}, { _, _ -> }, {}, {}, {}, {}, stills)
    private val strip = Strip("phone", listOf(Column(ColumnId(1), listOf(Place(WindowKind.WINDOW, "a", key)))))

    // The JVM's stub has a constructor, which Android's own hides.
    private val still = Bitmap::class.java.getDeclaredConstructor().apply { isAccessible = true }.newInstance()

    private fun show(page: ShellPage, title: String = "a", onMonitor: Boolean = false) = pool.sync(strip, mapOf(key to WindowEntry(key, "a", "a", title, Origin.User, page = page, onMonitor = onMonitor)))

    @Test
    fun aStillLastsAsLongAsItsWindowsPage() {
        val page = ShellPage { _, _ -> error("not opened") }
        show(page)
        stills.put(key, still)
        show(page, "another title")
        assertSame(still, stills[key])
        show(ShellPage { _, _ -> error("not opened") })
        assertNull("of what the window no longer shows", stills[key])
    }

    @Test
    fun aCardSaysThatItsWindowIsOnTheMonitor() {
        val page = ShellPage { _, _ -> error("not opened") }
        show(page, "Editor")
        assertEquals("Editor", pool.pages.first().spoken)
        show(page, "Editor", onMonitor = true)
        assertEquals("Editor, on the monitor", pool.pages.first().spoken)
        assertEquals("Launcher", pool.pages.last().spoken)
    }
}
