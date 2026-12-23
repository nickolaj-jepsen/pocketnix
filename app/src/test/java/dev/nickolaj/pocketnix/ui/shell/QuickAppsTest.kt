package dev.nickolaj.pocketnix.ui.shell

import dev.nickolaj.pocketnix.gui.AppCatalog
import dev.nickolaj.pocketnix.gui.AppEntry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class QuickAppsTest {
    @get:Rule val tmp = TemporaryFolder()

    private val catalog by lazy {
        AppCatalog(tmp.root).apply {
            update(listOf(AppEntry("a", "Zed"), AppEntry("b", "Files"), AppEntry("c", "calculator"), AppEntry("d", "Panel", noDisplay = true)))
        }
    }

    private fun quick(count: Int) = catalog.quick(count).map { it.id }

    @Test
    fun withoutRecentAppsTheyComeByName() = assertEquals(listOf("c", "b", "a"), quick(4))

    @Test
    fun recentAppsComeFirstAndOnce() {
        catalog.launched("b")
        catalog.launched("a")
        assertEquals(listOf("a", "b", "c"), quick(4))
        assertEquals(listOf("a", "b"), quick(2))
    }

    @Test
    fun aHiddenAppIsNotOfferedThoughItWasOpened() {
        catalog.launched("d")
        assertEquals(listOf("c", "b", "a"), quick(4))
    }
}
