package dev.nickolaj.pocketnix.ui

import dev.nickolaj.pocketnix.KnobRegistry
import dev.nickolaj.pocketnix.KnobRow
import dev.nickolaj.pocketnix.core.Knob
import dev.nickolaj.pocketnix.core.KnobValues
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KnobFormTest {
    private class Values : KnobValues {
        val stored = HashMap<String, Any>()

        @Suppress("UNCHECKED_CAST")
        override fun <T : Any> get(knob: Knob<T>): T = stored[knob.id] as T? ?: knob.default

        override fun <T : Any> set(knob: Knob<T>, value: T) {
            stored[knob.id] = value
        }

        override fun <T : Any> flow(knob: Knob<T>): StateFlow<T> = MutableStateFlow(get(knob))
    }

    private val memory = KnobRow(KnobRegistry.memoryMb, "Memory")
    private val network = KnobRow(KnobRegistry.network, "Network")
    private val values = Values()
    private val form = KnobForm(values)

    /** The capabilities flipped with the dialog open: a row it didn't start with must not kill the process. */
    @Test
    fun aRowThatAppearsLaterHasItsStoredValue() {
        values[KnobRegistry.network] = false
        assertEquals("2048", form.field(memory))
        assertEquals(false, form.field(network))
        assertTrue(form.valid(listOf(memory, network)))
    }

    @Test
    fun whatWasTypedOutlivesTheRowsChanging() {
        form.edit(memory, "4096")
        form.save(listOf(network))
        assertEquals(mapOf<String, Any>(), values.stored)
        assertEquals("4096", form.field(memory))
    }

    @Test
    fun onlyAValidChangeIsSaved() {
        form.edit(memory, "1")
        assertFalse(form.valid(listOf(memory)))
        form.save(listOf(memory))
        assertEquals(2048, values[KnobRegistry.memoryMb])

        form.edit(memory, "4096")
        assertTrue(form.valid(listOf(memory)))
        form.save(listOf(memory))
        assertEquals(4096, values[KnobRegistry.memoryMb])
    }
}
