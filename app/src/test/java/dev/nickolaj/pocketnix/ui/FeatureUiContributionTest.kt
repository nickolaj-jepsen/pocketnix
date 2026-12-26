package dev.nickolaj.pocketnix.ui

import dev.nickolaj.pocketnix.agent.FakeAgent
import dev.nickolaj.pocketnix.core.Banner
import dev.nickolaj.pocketnix.core.Feature
import dev.nickolaj.pocketnix.core.FeatureContent
import dev.nickolaj.pocketnix.core.FeatureDialog
import dev.nickolaj.pocketnix.core.FeatureHarness
import dev.nickolaj.pocketnix.core.FeatureHost
import dev.nickolaj.pocketnix.core.FeatureUi
import dev.nickolaj.pocketnix.core.MenuEntry
import dev.nickolaj.pocketnix.core.Origin
import dev.nickolaj.pocketnix.core.Requirement
import dev.nickolaj.pocketnix.core.RequirementPrompt
import dev.nickolaj.pocketnix.core.UndoOffer
import dev.nickolaj.pocketnix.core.WindowEntry
import dev.nickolaj.pocketnix.core.WindowFocusRequest
import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.WindowKind
import dev.nickolaj.pocketnix.core.WindowList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/** What features contribute reaches [MainUi], the main screen's state, through a [dev.nickolaj.pocketnix.core.Features] host. */
class FeatureUiContributionTest {
    private val harness = FeatureHarness()
    private val agent = FakeAgent { conn -> while (conn.readJson() != null) Unit }

    @After
    fun tearDown() {
        harness.close()
        agent.close()
    }

    /** A feature that contributes one of each kind, named after it, from [attach] until [detach]; [failAttach] throws after it has. */
    private class Fake(override val id: String, private val failAttach: Boolean = false) : Feature {
        private val content = object : FeatureContent {}
        private val banners = MutableStateFlow(emptyList<Banner>())
        private val menu = MutableStateFlow(emptyList<MenuEntry>())
        private val dialogs = MutableStateFlow(emptyList<FeatureDialog>())
        private val prompts = MutableStateFlow(emptyList<RequirementPrompt>())
        private val windows = MutableStateFlow(WindowList())
        val undo = MutableStateFlow<UndoOffer?>(null)

        override val ui = object : FeatureUi {
            override val banners = this@Fake.banners
            override val menuEntries = menu
            override val dialogs = this@Fake.dialogs
            override val requirements = prompts
            override val windows = this@Fake.windows
            override val focusRequests = MutableStateFlow<WindowFocusRequest?>(null)
            override val undo = this@Fake.undo
        }

        override fun attach(host: FeatureHost, scope: CoroutineScope) {
            contribute()
            check(!failAttach) { "attach of $id failed" }
        }

        fun contribute() {
            banners.value = listOf(Banner(id, "banner of $id"))
            menu.value = listOf(MenuEntry(id, "entry of $id") {})
            dialogs.value = listOf(FeatureDialog(id, content) {})
            prompts.value = listOf(RequirementPrompt(Requirement(id, false, "fix of $id"), "prompt of $id", null))
            val key = WindowKey("local", WindowKind.TERMINAL, id)
            windows.value = WindowList("local", setOf(key.kind), listOf(WindowEntry(key, id, "", "window of $id", Origin.User, page = content)))
        }

        override fun detach(closeWindows: Boolean) {
            banners.value = emptyList()
            menu.value = emptyList()
            dialogs.value = emptyList()
            prompts.value = emptyList()
            windows.value = WindowList()
        }
    }

    /** Each kind's contributor ids in [ui], as the screen would read them. */
    private fun shown(ui: MainUi) = listOf(
        ui.banners.value.map { it.id },
        ui.menuEntries.value.map { it.id },
        ui.dialogs.value.map { it.id },
        ui.requirements.value.map { it.requirement.id },
        ui.windows.flatMap { list -> list.value.entries.map { it.key.id } }
    )

    private fun everyKind(vararg ids: String) = List(5) { ids.toList() }

    private fun mainUi(vararg features: Feature) = MainUi(harness.scope, features.mapNotNull { it.ui })

    private fun awaitShown(ui: MainUi, vararg ids: String) {
        harness.awaitTrue("every kind to show ${ids.toList()}") { shown(ui) == everyKind(*ids) }
    }

    @Test
    fun theUnionOfTwoFeaturesReachesTheScreensState() {
        val one = Fake("one")
        val two = Fake("two")
        val ui = mainUi(one, two)
        assertEquals(everyKind(), harness.onHost { shown(ui) })
        harness.start(agent.dialer, listOf(one, two))
        awaitShown(ui, "one", "two")
    }

    @Test
    fun anyFeaturesUndoIsOfferedUntilItEndsIt() {
        val one = Fake("one")
        val two = Fake("two")
        val ui = mainUi(one, two)
        two.undo.value = UndoOffer("undo of two") {}
        harness.awaitTrue("the offer") { ui.undo.value?.text == "undo of two" }
        two.undo.value = null
        harness.awaitTrue("its end") { ui.undo.value == null }
    }

    @Test
    fun everyKindDisappearsWhenItsFeaturesDetach() {
        val one = Fake("one")
        val two = Fake("two")
        val ui = mainUi(one, two)
        harness.start(agent.dialer, listOf(one, two))
        awaitShown(ui, "one", "two")
        harness.running.value = false
        awaitShown(ui)
    }

    @Test
    fun aFeatureDetachedAloneTakesOnlyItsOwnAway() {
        val failing = Fake("failing", failAttach = true)
        val staying = Fake("staying")
        val ui = mainUi(failing, staying)
        failing.contribute()
        awaitShown(ui, "failing")
        // The host detaches what fails to attach, at once.
        harness.start(agent.dialer, listOf(failing, staying))
        awaitShown(ui, "staying")
    }

    @Test
    fun anOrderReplacesTheContributorsOrder() {
        val one = Fake("one")
        val two = Fake("two")
        val ui = MainUi(harness.scope, listOf(one.ui, two.ui), MainUiOrder(menu = { ranked(it, listOf("two", "one")) { e -> e.id } }))
        harness.start(agent.dialer, listOf(one, two))
        harness.awaitTrue("both entries") { ui.menuEntries.value.size == 2 }
        assertEquals(listOf("two", "one"), harness.onHost { ui.menuEntries.value.map { it.id } })
    }

    @Test
    fun whatAnOrderDoesNotNameGoesLast() {
        assertEquals(listOf("b", "a", "c", "d"), ranked(listOf("c", "a", "d", "b"), listOf("b", "a")) { it })
    }
}
