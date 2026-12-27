package dev.nickolaj.pocketnix.gui

import dev.nickolaj.pocketnix.gui.TextInputModel.Op
import dev.nickolaj.pocketnix.gui.TextInputModel.Target
import kotlin.math.max
import kotlin.math.min
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TextInputModelTest {
    /**
     * A guest client as text-input-v3 and its keyboard leave it: surrounding
     * text without the preedit, the cursor, and the preedit shown there.
     */
    private class Client(var text: String = "", var cursor: Int = text.length, var anchor: Int = cursor) {
        var preedit = ""
        var serial = 0

        /** As GTK and Qt take a batch: edits as they arrive, keys queued until after. */
        fun apply(ops: List<Op>) {
            ops.filterIsInstance<Op.Edit>().forEach(::apply)
            ops.filter { it !is Op.Edit }.forEach(::apply)
        }

        fun apply(op: Op) {
            when (op) {
                is Op.Edit -> {
                    serial++
                    val e = op.edit
                    preedit = ""
                    val lo = min(anchor, cursor)
                    val hi = max(anchor, cursor)
                    val start = back(lo, e.deleteBefore)
                    val end = forward(hi, e.deleteAfter)
                    val kept = text.substring(lo, hi)
                    text = text.substring(0, start) + kept + text.substring(end)
                    // A commit replaces the selection; without one, the selection stays.
                    if (e.commit.isNotEmpty()) {
                        insert(start, start + kept.length, e.commit)
                    } else {
                        val shift = lo - start
                        anchor -= shift
                        cursor -= shift
                    }
                    preedit = e.preedit
                }

                is Op.Type -> insert(min(anchor, cursor), max(anchor, cursor), op.text)

                is Op.Key -> repeat(op.count) { key(op.key, op.mods and GuiWire.MOD_SHIFT != 0) }
            }
        }

        private fun insert(lo: Int, hi: Int, t: String) {
            text = text.substring(0, lo) + t + text.substring(hi)
            cursor = lo + t.length
            anchor = cursor
        }

        private fun key(code: Int, shift: Boolean) {
            val lo = min(anchor, cursor)
            val hi = max(anchor, cursor)
            when (code) {
                TextInputModel.KEY_LEFT, TextInputModel.KEY_RIGHT -> {
                    val right = code == TextInputModel.KEY_RIGHT
                    if (!shift && lo != hi) {
                        cursor = if (right) hi else lo
                    } else {
                        cursor = if (right) text.offsetByCodePoints(cursor, if (cursor < text.length) 1 else 0) else text.offsetByCodePoints(cursor, if (cursor > 0) -1 else 0)
                    }
                    if (!shift) anchor = cursor
                }

                TextInputModel.KEY_BACKSPACE, TextInputModel.KEY_DELETE -> {
                    if (lo != hi) {
                        insert(lo, hi, "")
                    } else if (code == TextInputModel.KEY_BACKSPACE && cursor > 0) {
                        insert(text.offsetByCodePoints(cursor, -1), cursor, "")
                    } else if (code == TextInputModel.KEY_DELETE && cursor < text.length) {
                        insert(cursor, text.offsetByCodePoints(cursor, 1), "")
                    }
                }
            }
        }

        private fun back(from: Int, bytes: Int): Int {
            var i = from
            while (i > 0 && Utf8.length(text, i, from) < bytes) i--
            return i
        }

        private fun forward(from: Int, bytes: Int): Int {
            var i = from
            while (i < text.length && Utf8.length(text, from, i) < bytes) i++
            return i
        }

        fun state(session: Int = 1, applied: Int = serial) = TextInputState(
            1, session, applied, text, cursor, anchor, "normal", emptySet(), null
        )
    }

    private fun session(client: Client, target: Target = Target.CLIENT) = TextInputModel().apply { reset(target, client.state()) }

    /**
     * Flushes [m] into [c], with the client's state releasing a held edit,
     * and checks the client ended up showing the copy's text.
     */
    private fun flush(m: TextInputModel, c: Client): List<Op> {
        val ops = ArrayList<Op>()
        do {
            val batch = m.flush()
            c.apply(batch)
            ops += batch
            m.lastSerial = c.serial
        } while (m.held && m.client(c.state()) == TextInputModel.Agreement.CAUGHT_UP)
        assertTrue("nothing left held", !m.held)
        if (m.target != Target.KEYS) assertEquals("the client's text and preedit", m.text, c.text.replaceRange(c.cursor, c.cursor, c.preedit))
        return ops
    }

    @Test
    fun composingShowsAsThePreeditAndCommitsIntoTheText() {
        val c = Client()
        val m = session(c)
        m.setComposingText("h", 1)
        assertEquals(listOf(Op.Edit(ImeEdit(preedit = "h"))), flush(m, c))
        m.setComposingText("he", 1)
        flush(m, c)
        m.setComposingText("hel", 1)
        flush(m, c)
        m.commitText("hello ", 1)
        assertEquals(listOf(Op.Edit(ImeEdit(commit = "hello "))), flush(m, c))
        assertEquals("hello ", c.text)
        assertEquals(6, c.cursor)
    }

    @Test
    fun aBatchOfEditsIsOneEdit() {
        // Gboard reverting an autocorrection: delete the word, commit another, in one batch.
        val c = Client("teh ")
        val m = session(c)
        m.deleteSurroundingText(4, 0)
        m.commitText("the ", 1)
        val ops = flush(m, c)
        assertEquals(1, ops.size)
        assertEquals("the ", c.text)
    }

    @Test
    fun deletesAreInBytesAndNeverSplitACharacter() {
        val c = Client("aø😀")
        val m = session(c)
        // One UTF-16 unit of the emoji: the whole emoji goes.
        m.deleteSurroundingText(1, 0)
        assertEquals(listOf(Op.Edit(ImeEdit(deleteBefore = 4))), flush(m, c))
        m.client(c.state())
        m.deleteSurroundingTextInCodePoints(1, 0)
        assertEquals(listOf(Op.Edit(ImeEdit(deleteBefore = 2))), flush(m, c))
        assertEquals("a", c.text)
    }

    @Test
    fun thePreeditCursorIsInBytesOfThePreedit() {
        val c = Client()
        val m = session(c)
        m.setComposingText("ø€", 1)
        m.setSelection(1, 1)
        val ops = flush(m, c)
        assertEquals(listOf(Op.Edit(ImeEdit(preedit = "ø€", preeditCursorBegin = 2, preeditCursorEnd = 2))), ops)
    }

    @Test
    fun aWordTheImeComposesAgainIsEditedWhereItStands() {
        val c = Client("hello world")
        val m = session(c)
        m.setComposingRegion(6, 11)
        assertEquals(emptyList<Op>(), flush(m, c))
        m.setComposingText("words", 1)
        flush(m, c)
        assertEquals("hello words", c.text)
        assertEquals("nothing a client could drop", "", c.preedit)
        m.finishComposingText()
        assertEquals(emptyList<Op>(), flush(m, c))
        assertEquals(11, c.cursor)

        // The next word is a preedit as any.
        m.commitText(" ", 1)
        m.setComposingText("a", 1)
        flush(m, c)
        assertEquals("a", c.preedit)
    }

    @Test
    fun aPreeditThatTheImeWidensToTheWordBeforeItIsCommitted() {
        val c = Client("foot")
        val m = session(c)
        m.setComposingText("ball", 1)
        flush(m, c)
        m.setComposingRegion(0, 8)
        flush(m, c)
        assertEquals("football", c.text)
        assertEquals("", c.preedit)
    }

    @Test
    fun aComposingRegionAwayFromTheCursorMovesTheCursorOnlyForAnEdit() {
        val c = Client("hello world")
        val m = session(c)
        m.setComposingRegion(0, 5)
        assertEquals(emptyList<Op>(), flush(m, c))
        assertEquals(11, c.cursor)
        m.commitText("Hello", 1)
        flush(m, c)
        assertEquals("Hello world", c.text)
        assertEquals(5, c.cursor)
    }

    @Test
    fun selectionsGoAsArrowKeys() {
        val c = Client("abc")
        val m = session(c)
        m.setSelection(1, 1)
        assertEquals(listOf(Op.Key(TextInputModel.KEY_LEFT, 2)), flush(m, c))
        m.setSelection(0, 3)
        flush(m, c)
        assertEquals(0 to 3, c.anchor to c.cursor)
        // Typing over a selection replaces it.
        m.commitText("x", 1)
        flush(m, c)
        assertEquals("x", c.text)
    }

    @Test
    fun typingOverTheClientsSelectionIsOneCommit() {
        val c = Client("foo bar", cursor = 3, anchor = 0)
        val m = session(c)
        m.commitText("x", 1)
        assertEquals(listOf(Op.Edit(ImeEdit(commit = "x"))), flush(m, c))
        assertEquals("x bar", c.text)
        // A replacement that keeps the selection's first letter still replaces all of it.
        val c2 = Client("foo bar", cursor = 0, anchor = 3)
        val m2 = session(c2)
        m2.commitText("f", 1)
        flush(m2, c2)
        assertEquals("f bar", c2.text)
    }

    @Test
    fun anEditWaitsForTheKeysBeforeIt() {
        // Gboard recomposing the word before the space just typed.
        val c = Client("helo ")
        val m = session(c)
        m.setComposingRegion(0, 4)
        m.setComposingText("hello", 1)
        val first = m.flush()
        assertTrue("keys first", first.isNotEmpty() && first.all { it is Op.Key })
        assertTrue(m.held)
        assertTrue("nothing more while held", m.flush().isEmpty())
        c.apply(first)
        assertEquals(TextInputModel.Agreement.CAUGHT_UP, m.client(c.state()))
        c.apply(m.flush())
        assertEquals("hello ", c.text)
    }

    @Test
    fun aHeldEditGoesUnheldWhenTheClientSaysNothing() {
        val c = Client("helo ")
        val m = session(c)
        m.setComposingRegion(0, 4)
        m.setComposingText("hello", 1)
        c.apply(m.flush())
        assertTrue(m.held)
        c.apply(m.flush(hold = false))
        assertTrue(!m.held)
        assertEquals("hello ", c.text)
    }

    @Test
    fun aDeleteKeyIsPredicted() {
        val c = Client("abc")
        val m = session(c)
        val op = m.deleteKey(forward = false)
        c.apply(op)
        assertEquals("ab", m.text)
        assertEquals(TextInputModel.Agreement.AGREES, m.client(c.state()))
    }

    @Test
    fun aDeleteKeyWhileTheClientDisagreesIsSentOnce() {
        // The first took the completion alone, and the next come before that has lasted.
        val c = Client("youtube.com/", cursor = 7)
        val m = session(c)
        m.deleteKey(forward = false)
        c.text = "youtube"
        assertEquals(TextInputModel.Agreement.DISAGREES, m.client(c.state()))
        repeat(3) {
            assertEquals(emptyList<Op>(), m.flush(hold = false))
            c.apply(m.deleteKey(forward = false))
            m.client(c.state())
        }
        m.resync()
        assertEquals("yout", c.text)
        assertEquals("yout", m.text)
    }

    @Test
    fun aStateBehindTheEditsSentIsIgnored() {
        val c = Client()
        val m = session(c)
        m.commitText("a", 1)
        flush(m, c)
        m.commitText("b", 1)
        flush(m, c)
        assertEquals(TextInputModel.Agreement.AHEAD, m.client(c.state().copy(applied = 1, text = "a", cursor = 1, anchor = 1)))
        assertEquals(TextInputModel.Agreement.AGREES, m.client(c.state()))
        assertEquals("ab", m.text)
    }

    @Test
    fun aStateFromJustBeforeAnEditIsLate() {
        // Firefox tells of an edit in a page with the next one.
        val c = Client("abc")
        val m = session(c)
        val late = c.state()
        m.commitText("d", 1)
        flush(m, c)
        assertEquals(TextInputModel.Agreement.DISAGREES, m.client(late.copy(applied = c.serial)))
        c.apply(m.ask())
        m.lastSerial = c.serial
        assertNull("it doesn't answer", m.resync())
        assertEquals("abcd", m.text)
    }

    @Test
    fun aClientThatAnswersWithTheTextFromBeforeAnEditRefusedIt() {
        val c = Client("abc")
        val m = session(c)
        val refused = c.state()
        m.commitText("d", 1)
        flush(m, c)
        assertEquals(TextInputModel.Agreement.DISAGREES, m.client(refused.copy(applied = c.serial)))
        assertTrue(m.asks)
        c.apply(m.ask())
        m.lastSerial = c.serial
        assertFalse("once", m.asks)
        assertEquals(TextInputModel.Agreement.ANSWERED, m.client(refused.copy(applied = c.serial)))
        m.resync()
        assertEquals("abc", m.text)
    }

    /** Chromium deletes from the text it last told of, and tells of an edit with the next `done`. */
    @Test
    fun aDeleteFromTextTheClientHasntToldOfHasItTellFirst() {
        val c = Client()
        val m = session(c)
        m.commitText("ab", 1)
        flush(m, c)
        m.deleteSurroundingText(1, 0)
        assertEquals(listOf(Op.Edit(ImeEdit()), Op.Edit(ImeEdit(deleteBefore = 1))), flush(m, c))
        m.client(c.state())
        m.deleteSurroundingText(1, 0)
        assertEquals(listOf(Op.Edit(ImeEdit(deleteBefore = 1))), flush(m, c))
    }

    /** Chromium takes a commit of the preedit for no change, and neither tells of it nor deletes from it. */
    @Test
    fun aCommittedPreeditIsDeletedWithKeysUntilTheClientTellsOfIt() {
        val c = Client()
        val m = session(c)
        m.setComposingText("cta", 1)
        flush(m, c)
        m.finishComposingText()
        flush(m, c)
        m.deleteSurroundingText(3, 0)
        m.commitText("act", 1)
        assertEquals(listOf(Op.Key(TextInputModel.KEY_BACKSPACE, 3), Op.Edit(ImeEdit(commit = "act"))), flush(m, c))
        m.client(c.state())
        m.deleteSurroundingText(3, 0)
        assertEquals(listOf(Op.Edit(ImeEdit(deleteBefore = 3))), flush(m, c))
    }

    /** A page that rewrites its field on each input ends Chromium's composition, and the preedit is text. */
    @Test
    fun aFieldThatUpperCasesWhatIsComposedHasItOnce() {
        val c = Client()
        val m = session(c)

        fun upperCased() {
            val at = c.cursor + c.preedit.length
            c.text = c.text.replaceRange(c.cursor, c.cursor, c.preedit).uppercase()
            c.cursor = at
            c.anchor = at
            c.preedit = ""
        }

        fun send(ops: List<Op>) {
            c.apply(ops)
            m.lastSerial = c.serial
            upperCased()
        }

        for (word in listOf("h", "he", "hel")) {
            m.setComposingText(word, 1)
            send(m.flush())
            if (m.client(c.state()) == TextInputModel.Agreement.CAUGHT_UP) {
                send(m.flush())
                m.client(c.state())
                send(m.resync()!!.first)
                m.client(c.state())
            }
        }
        m.commitText("hello", 1)
        send(m.flush())
        assertEquals("HELLO", c.text)
        assertEquals(TextInputModel.Agreement.COMPLETED, m.client(c.state()))
        assertEquals("HELLO", m.text)
    }

    @Test
    fun aClientThatChangedItsTextIsFollowedOnlyIfItStaysChanged() {
        val c = Client("abc")
        val m = session(c)
        m.setSelection(1, 1)
        flush(m, c)
        // Between the two keys that took it there.
        assertEquals(TextInputModel.Agreement.DISAGREES, m.client(c.state().copy(cursor = 2, anchor = 2)))
        assertEquals(TextInputModel.Agreement.AGREES, m.client(c.state()))
        assertNull("the next state agreed: nothing to fix", m.resync())

        // The app cleared the field itself.
        c.text = ""
        c.cursor = 0
        c.anchor = 0
        assertEquals(TextInputModel.Agreement.DISAGREES, m.client(c.state()))
        val (ops, startOver) = m.resync()!!
        assertTrue(ops.isEmpty())
        assertFalse("its new cursor tells the IME", startOver)
        assertEquals("", m.text)
    }

    @Test
    fun aResyncKeepsThePreeditAtTheClientsCursor() {
        val c = Client("abc")
        val m = session(c)
        m.setComposingText("xy", 1)
        flush(m, c)
        c.cursor = 1
        c.anchor = 1
        m.client(c.state())
        val (ops, startOver) = m.resync()!!
        assertTrue(ops.isEmpty())
        assertFalse(startOver)
        assertEquals("axybc", m.text)
        assertEquals(3, m.cursor)
        m.commitText("xyz", 1)
        flush(m, c)
        assertEquals("axyzbc", c.text)
    }

    @Test
    fun anImeStartsOverOnTextThatChangedUnderItsCursorOrTheWordItComposes() {
        val c = Client("abc")
        val m = session(c)
        c.text = "ABC"
        m.client(c.state())
        assertTrue("the cursor didn't move", m.resync()!!.second)

        m.setComposingRegion(0, 3)
        c.text = ""
        c.cursor = 0
        c.anchor = 0
        m.client(c.state())
        assertTrue("it was composing", m.resync()!!.second)
    }

    @Test
    fun aCompletionAfterTheCursorLeavesTheComposingTextAlone() {
        val c = Client("youtube.com/", cursor = 1)
        val m = session(c)
        m.setComposingText("o", 1)
        flush(m, c)
        // The completion was selected, which the preedit replaced.
        c.text = "y"
        assertEquals(TextInputModel.Agreement.COMPLETED, m.client(c.state()))
        assertNull("nothing to fix", m.resync())
        assertTrue(m.composing)
        assertEquals("yo", m.text)
        m.commitText("ou ", 1)
        flush(m, c)
        assertEquals("you ", c.text)
    }

    @Test
    fun aCompletionThatTheClientSaysIsSelectedIsReplacedByWhatIsTyped() {
        val c = Client()
        val m = session(c)
        m.commitText("y", 1)
        flush(m, c)
        c.text = "youtube.com/"
        c.anchor = c.text.length
        assertEquals(TextInputModel.Agreement.COMPLETED, m.client(c.state()))
        assertEquals(1 to 12, m.selectionStart to m.selectionEnd)
        m.commitText("a", 1)
        flush(m, c)
        assertEquals("ya", c.text)
    }

    @Test
    fun withoutATextInputCommittedTextIsTyped() {
        val m = TextInputModel().apply { reset(Target.KEYS) }
        m.setComposingText("wor", 1)
        assertTrue("the composing text waits", m.flush().isEmpty())
        m.commitText("word ", 1)
        assertEquals(listOf(Op.Type("word ")), m.flush())
        m.deleteSurroundingText(1, 0)
        assertEquals(listOf(Op.Key(TextInputModel.KEY_BACKSPACE, 1)), m.flush())
        m.commitText("ø€", 1)
        assertEquals(listOf(Op.Type("ø€")), m.flush())
    }

    @Test
    fun withoutSurroundingTextCommitsAreTypedAndOnlyThePreeditIsAnEdit() {
        val c = Client()
        val m = TextInputModel().apply { reset(Target.BLIND, TextInputState(1, 1, 0, null, 0, 0, "terminal", emptySet(), null)) }
        m.setComposingText("hel", 1)
        assertEquals(listOf(Op.Edit(ImeEdit(preedit = "hel"))), flush(m, c))
        m.commitText("hello", 1)
        assertEquals(listOf(Op.Edit(ImeEdit()), Op.Type("hello")), flush(m, c))
    }

    /** Chromium has no text to tell of in an empty field, and then does. */
    @Test
    fun aTextInputThatComesToHaveTextIsFollowed() {
        val c = Client()
        val m = TextInputModel().apply { reset(Target.BLIND, c.state().copy(text = null)) }
        m.setComposingText("h", 1)
        flush(m, c)
        assertEquals(TextInputModel.Agreement.AGREES, m.client(c.state().copy(text = null)))
        assertEquals(Target.BLIND, m.target)
        assertEquals(TextInputModel.Agreement.AGREES, m.client(c.state()))
        assertEquals(Target.CLIENT, m.target)
        m.commitText("hello ", 1)
        assertEquals(listOf(Op.Edit(ImeEdit(commit = "hello "))), flush(m, c))

        // Emptied again, as a chat does with what's sent.
        m.newLine()
        assertEquals(TextInputModel.Agreement.DISAGREES, m.client(c.state().copy(text = null)))
        m.resync()
        assertEquals("", m.text)
    }

    @Test
    fun aTextInputWhoseFirstTextIsntWhatWasTypedIsFollowedOnceThatLasts() {
        val c = Client()
        val m = TextInputModel().apply { reset(Target.BLIND, c.state().copy(text = null)) }
        m.commitText("hello", 1)
        flush(m, c)
        c.cursor = 0
        c.anchor = 0
        assertEquals(TextInputModel.Agreement.DISAGREES, m.client(c.state()))
        m.resync()
        assertEquals("hello", m.textAfterCursor(9))
    }

    @Test
    fun withoutSurroundingTextDeletesAreKeysAndThePreeditStepsAside() {
        val c = Client()
        val m = TextInputModel().apply { reset(Target.BLIND, TextInputState(1, 1, 0, null, 0, 0, "terminal", emptySet(), null)) }
        m.commitText("ab", 1)
        flush(m, c)
        m.setComposingText("x", 1)
        flush(m, c)
        // Android deletes before the composing text.
        m.deleteSurroundingText(1, 0)
        val ops = flush(m, c)
        assertEquals(listOf(Op.Edit(ImeEdit()), Op.Key(TextInputModel.KEY_BACKSPACE, 1), Op.Edit(ImeEdit(preedit = "x"))), ops)
        assertEquals("a", c.text)
    }

    @Test
    fun anImeCursorAfterTheInsertedTextFollowsAndroidsRule() {
        val c = Client("ab")
        val m = session(c)
        m.setSelection(1, 1)
        flush(m, c)
        // newCursorPosition 0: before the inserted text.
        m.commitText("X", 0)
        flush(m, c)
        assertEquals("aXb", c.text)
        assertEquals(1, c.cursor)
        assertEquals("a", m.textBeforeCursor(10))
        assertEquals("Xb", m.textAfterCursor(10))
    }

    @Test
    fun utf8OffsetsMapToCharacterStarts() {
        val s = "aø😀€"
        assertEquals(10, Utf8.length(s))
        assertEquals(1, Utf8.index(s, 1))
        assertEquals("the middle of ø is ø", 1, Utf8.index(s, 2))
        assertEquals(2, Utf8.index(s, 3))
        assertEquals("the middle of the emoji is the emoji", 2, Utf8.index(s, 5))
        assertEquals(4, Utf8.index(s, 7))
        assertEquals(s.length, Utf8.index(s, 99))
        assertEquals(0, Utf8.index(s, -3))
    }
}
