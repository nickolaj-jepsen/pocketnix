package dev.nickolaj.pocketnix.files

import android.content.ClipData
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.EngineCapabilities
import dev.nickolaj.pocketnix.core.GuestRecord
import java.io.InputStream
import java.io.OutputStream
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiHostFilesTest {
    private class StubClipboard : PhoneClipboard {
        var lastText: String? = null
        override fun seen(clip: ClipData): ClipSnapshot? = null
        override fun putText(label: String, text: String, sensitive: Boolean) {
            lastText = text
        }
        override fun putData(label: String, mime: String, sensitive: Boolean, fill: (OutputStream) -> Unit) {}
        override fun <T> withData(mime: String, onPhone: Boolean, send: (Long, InputStream) -> T): T = error("unused")
        override fun forget() {}
    }

    private class StubGuests(private val rec: GuestRecord) : ClipboardGuests {
        override val saved get() = rec
        override val connected get() = rec
        override val engine get() = EngineCapabilities.REMOTE.copy(power = true, localDisk = true)
        override fun read(guest: GuestRecord, key: String): String? = null
        override fun write(guest: GuestRecord, key: String, value: String) {}
        override fun remove(guest: GuestRecord, key: String) {}
    }

    @Test
    fun rootIdKeepsLocalAndNamespacesRemotes() {
        assertEquals("guest", GuestDocumentsProvider.rootId(GuestRecord.LOCAL_ID))
        assertEquals("guest:desk", GuestDocumentsProvider.rootId("desk"))
    }

    @Test
    fun backgroundClipboardFeatureIgnoresGuestCopyAndFocusRead() {
        var focused = false
        val phone = StubClipboard()
        val feature = ClipboardFeature(phone, "test", StubGuests(GuestRecord.Local("Phone", "avf"))) { focused }

        var read = false
        feature.focused {
            read = true
            null
        }
        assertFalse(read)

        feature.events.getValue(Wire.TYPE_GUEST_CLIPBOARD).invoke(JSONObject().put("type", Wire.TYPE_GUEST_CLIPBOARD).put("text", "secret"))
        assertNull("background host cannot overwrite Android clipboard", phone.lastText)

        focused = true
        feature.focused {
            read = true
            null
        }
        assertTrue(read)
        feature.events.getValue(Wire.TYPE_GUEST_CLIPBOARD).invoke(JSONObject().put("type", Wire.TYPE_GUEST_CLIPBOARD).put("text", "allowed"))
        assertEquals("allowed", phone.lastText)
    }
}
