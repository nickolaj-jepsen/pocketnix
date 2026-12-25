package dev.nickolaj.pocketnix.gui

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class GuestModifiersTest : SessionRig() {
    @Test
    fun aNewConnectionIsToldAgain() {
        connect()
        session.modifiers.tell(TERM, GuiWire.MOD_CAPS)
        assertNull(session.modifiers.tellChanged(TERM, GuiWire.MOD_CAPS))
        conn.output.close()
        accept("i-1")
        assertNotNull(session.modifiers.tellChanged(TERM, GuiWire.MOD_CAPS))
    }
}
