package dev.nickolaj.pocketnix.gui

import android.view.SurfaceControl
import org.junit.Assert.assertEquals
import org.junit.Test

class FirstPictureTest {
    private var drawn = 0
    private val listeners = ArrayList<SurfaceControl.TransactionCommittedListener>()
    private val first = FirstPicture { drawn++ }

    /** Applies a transaction, with a picture in it or not. */
    private fun transaction(picture: Boolean) {
        if (picture) first.put()
        first.sent { listeners += it }
    }

    @Test
    fun aTransactionWithoutAPictureIsNotWaitedOn() {
        transaction(picture = false)
        assertEquals(0, listeners.size)
    }

    @Test
    fun aPictureCountsOnceItIsCommitted() {
        transaction(picture = false)
        transaction(picture = true)
        assertEquals(0, drawn)
        listeners.single().onTransactionCommitted()
        assertEquals(1, drawn)
    }

    @Test
    fun onlyTheFirstPictureIsTold() {
        transaction(picture = true)
        transaction(picture = true)
        transaction(picture = false)
        listeners.forEach { it.onTransactionCommitted() }
        assertEquals(1, drawn)
    }
}
