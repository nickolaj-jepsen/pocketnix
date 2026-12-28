package dev.nickolaj.pocketnix.terminal

import dev.nickolaj.pocketnix.agent.Forward
import dev.nickolaj.pocketnix.core.MenuEntry
import dev.nickolaj.pocketnix.coreui.toAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalMenuTest {
    @Test
    fun aTapOpensAHyperlinkUnlessTheProgramTracksTheMouse() {
        assertEquals(TapAction.Open("https://a.example"), tapAction("https://a.example", mouseTracking = false))
        assertEquals(TapAction.Keyboard, tapAction("https://a.example", mouseTracking = true))
        assertEquals(TapAction.Keyboard, tapAction(null, mouseTracking = false))
    }

    private fun menu(canPaste: Boolean = true, erases: Boolean = false, reset: () -> Unit = {}, jumpToPrompt: ((Int) -> Unit)? = null) = terminalMenu(pasteEntry(canPaste) {}, linksEntry({ emptyList() }) {}, resetEntry(erases, reset), jumpToPrompt)

    private fun List<MenuEntry>.entry(label: String) = single { it.label == label }

    @Test
    fun theMenuHasWhatActsOnTheTextInOrder() {
        assertEquals(listOf("Paste", "Open link…", "Previous prompt", "Next prompt", "Reset terminal"), menu(jumpToPrompt = {}).map { it.label })
    }

    @Test
    fun pasteIsGreyWithNothingToPaste() {
        assertEquals(false, menu(canPaste = false).entry("Paste").enabled)
        assertEquals(true, menu(canPaste = true).entry("Paste").enabled)
    }

    @Test
    fun theResetSaysWhereItErasesTheText() {
        assertEquals("Reset and clear", menu(erases = true).last().label)
        assertEquals("Reset terminal", menu(erases = false).last().label)
    }

    @Test
    fun openLinkListsTheLinksThereAreWhenItOpensAndOpensTheOneChosen() {
        val opened = mutableListOf<String>()
        var links = listOf("https://a.example")
        val entry = linksEntry({ links }) { opened += it }.toAction()
        links = listOf("https://b.example", "https://a.example")
        val page = entry.open()
        assertEquals(links, page.map { it.label })
        page.single { it.label == "https://a.example" }.run()
        assertEquals(listOf("https://a.example"), opened)
    }

    @Test
    fun openLinkSaysThatThereAreNone() {
        val entry = linksEntry({ emptyList() }) {}.toAction()
        assertEquals(true, entry.enabled)
        assertEquals(listOf("No links" to false), entry.open().map { it.label to it.enabled })
    }

    @Test
    fun onlyATerminalWhoseSessionIsKeptIsSaidToComeBack() {
        for (connecting in listOf(true, false)) {
            assertTrue("comes back" in waitsFor("Phone VM", connecting, kept = true))
            assertFalse("comes back" in waitsFor("Phone VM", connecting, kept = false))
        }
    }

    @Test
    fun promptJumpsShowOnlyForAnEngineWithThem() {
        val jumps = mutableListOf<Int>()
        val items = menu(jumpToPrompt = { jumps += it })
        items.entry("Previous prompt").run()
        items.entry("Next prompt").run()
        assertEquals(listOf(-1, 1), jumps)
        assertEquals(emptyList<MenuEntry>(), menu().filter { it.label == "Previous prompt" || it.label == "Next prompt" })
    }

    @Test
    fun aThrowingActionDoesNotEscape() {
        menu(reset = { throw IllegalStateException("boom") }).last().run()
    }

    @Test
    fun onlyWebAndGuestFileLinksOpen() {
        assertEquals(LinkTarget.Web("https://x"), classifyLink("https://x", "box"))
        assertEquals(LinkTarget.GuestFile("/home/u/a b"), classifyLink("file://box/home/u/a%20b", "box"))
        assertEquals(LinkTarget.GuestFile("/etc/hosts"), classifyLink("file:///etc/hosts", "box"))
        assertEquals(LinkTarget.GuestFile("/tmp/x"), classifyLink("file://localhost/tmp/x", null))
        assertEquals(LinkTarget.OtherHost("other"), classifyLink("file://other/x", "box"))
        for (url in listOf("intent:#Intent;action=android.intent.action.CALL;end", "content://com.android.contacts/contacts", "android-app://com.example/https/x")) {
            assertEquals(url, true, classifyLink(url, "box") is LinkTarget.Refused)
        }
    }

    @Test
    fun localhostLinksFollowAListeningForward() {
        val web = Forward("web", 8000, 18000, lan = false)
        assertEquals("http://localhost:18000/a?b=c#d", rewriteLocalhost("http://localhost:8000/a?b=c#d", listOf(web)))
        assertEquals("http://127.0.0.1:18000/", rewriteLocalhost("http://127.0.0.1:8000/", listOf(web)))
        // Not listening (another app holds 18000), so not among the forwards given.
        assertEquals("http://localhost:8000/", rewriteLocalhost("http://localhost:8000/", emptyList()))
        assertEquals("http://localhost:8000/", rewriteLocalhost("http://localhost:8000/", listOf(web.copy(udp = true))))
        assertEquals("http://example.org:8000/", rewriteLocalhost("http://example.org:8000/", listOf(web)))
        assertEquals("http://localhost:8080/", rewriteLocalhost("http://localhost:8080/", listOf(Forward("same", 8080, 8080, lan = false))))
    }

    @Test
    fun aLocalhostLinkToAnOfferedListenerAllowsThenOpensOnTheChosenPort() {
        val url = "http://localhost:8765/"
        val tap = webOpen(url, emptyList(), setOf(8765))
        assertEquals(WebOpen.AllowThenOpen(8765, url), tap)
        val allowed = listOf(Forward("web", 8765, 18765, lan = false))
        assertEquals("http://localhost:18765/", rewriteLocalhost((tap as WebOpen.AllowThenOpen).url, allowed))
        // Once its forward listens, the next tap just goes through it.
        assertEquals(WebOpen.Now("http://localhost:18765/"), webOpen(url, allowed, setOf(8765)))
    }

    @Test
    fun otherLocalhostLinksOpenWithoutAllowing() {
        val offerable = setOf(8765)
        assertEquals(WebOpen.Now("http://localhost:9000/"), webOpen("http://localhost:9000/", emptyList(), offerable))
        assertEquals(WebOpen.Now("http://example.org:8765/"), webOpen("http://example.org:8765/", emptyList(), offerable))
        assertEquals(WebOpen.Now("http://localhost:18000/"), webOpen("http://localhost:8000/", listOf(Forward("web", 8000, 18000, lan = false)), setOf(8000)))
    }

    @Test
    fun linksAreNewestFirstAndOnce() {
        val rows = listOf(
            BufferRow("old https://plain.example.", wraps = false),
            BufferRow("printf 'https://plain.example\\n'", wraps = false),
            BufferRow("link (see https://wrapped.exa", wraps = true),
            BufferRow("mple/a_(b))", wraps = false),
            BufferRow("x https://plain.example", wraps = false)
        )
        val hyperlinks = listOf(LinkAt("https://osc.example", row = -4, col = 0), LinkAt("file://box/tmp/f", row = 0, col = 0))
        assertEquals(
            listOf("https://plain.example", "file://box/tmp/f", "https://wrapped.example/a_(b)", "https://osc.example"),
            linkList(plainLinks(rows, firstRow = -4) + hyperlinks)
        )
    }

    @Test
    fun aWebLinkLaunchesWithItsSchemeLowercased() {
        assertEquals(LinkTarget.Web("https://x.example/Path"), classifyLink("HTTPS://x.example/Path", "box"))
    }

    @Test(timeout = 2_000)
    fun aRunawayUrlIsDroppedQuickly() {
        val rows = listOf(BufferRow("http://a" + ")".repeat(300_000), wraps = false), BufferRow("https://ok.example)", wraps = false))
        assertEquals(listOf("https://ok.example"), plainLinks(rows, firstRow = 0).map { it.url })
    }

    @Test(timeout = 2_000)
    fun manyBracketTailsTrimInLinearTime() {
        // At the cap, so each reaches trimUrl: quadratic trimming takes seconds here.
        val tail = "http://a" + ")".repeat(MAX_URL_CHARS - "http://a".length)
        val rows = List(400) { BufferRow(tail, wraps = false) }
        assertEquals(setOf("http://a"), plainLinks(rows, firstRow = 0).map { it.url }.toSet())
    }

    @Test
    fun anOverlongRunOffersNothingFromItsMiddle() {
        val rows = listOf(BufferRow("https://t.example/?r=" + "a".repeat(MAX_URL_CHARS) + "https://x.example", wraps = false))
        assertEquals(emptyList<String>(), plainLinks(rows, firstRow = 0).map { it.url })
    }

    @Test
    fun anOverlongHyperlinkIsLeftOut() {
        val links = listOf(LinkAt("https://x.example/" + "a".repeat(MAX_URL_CHARS), row = 1, col = 0), LinkAt("https://ok.example", row = 0, col = 0))
        assertEquals(listOf("https://ok.example"), linkList(links))
    }

    @Test
    fun openLinkKeepsTheNewestAndShortensLongLabels() {
        val links = (1..60).map { LinkAt("https://x.example/$it", row = it, col = 0) }
        val list = linkList(links)
        assertEquals(MAX_LINKS, list.size)
        assertEquals("https://x.example/60", list.first())

        val long = "https://x.example/" + "a".repeat(300)
        val opened = mutableListOf<String>()
        val entry = linksEntry({ listOf(long) }) { opened += it }.toAction().open().single()
        assertEquals(true, entry.label.length <= MAX_LINK_LABEL)
        entry.run()
        assertEquals(listOf(long), opened)
    }
}
