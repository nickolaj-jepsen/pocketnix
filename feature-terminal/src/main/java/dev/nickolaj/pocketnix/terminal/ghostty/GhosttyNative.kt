package dev.nickolaj.pocketnix.terminal.ghostty

import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The native terminal (`ghostty_jni.c`, over `ghostty_shim.h`). A handle is good
 * until [free], and calls on one handle must not overlap. Reads answer null for
 * no bytes.
 */
internal object GhosttyNative {
    private const val TAG = "GhosttyNative"

    /** Whether the library loaded: a build without Nix's libghostty-vt, or a release, has none. */
    val available: Boolean by lazy {
        runCatching { System.loadLibrary("pocketnix_ghostty") }.onFailure { Log.w(TAG, "no native terminal: $it") }.isSuccess
    }

    /** A new terminal's handle, 0 if it can't be made. [columns] and [rows] are positive and at most 65535. */
    external fun create(columns: Int, rows: Int, cellWidth: Int, cellHeight: Int, scrollback: Int, version: ByteArray): Long

    external fun free(handle: Long)

    /** A new terminal's colours in [write]'s palette layout, or null. */
    external fun defaultPalette(): IntArray?

    /** Takes [count] of [data] from [offset], which must lie inside it. */
    external fun write(handle: Long, data: ByteArray, offset: Int, count: Int)

    external fun resize(handle: Long, columns: Int, rows: Int, cellWidth: Int, cellHeight: Int)

    external fun reset(handle: Long)

    /** [palette] holds the 256 indexed colours, then the foreground, background and cursor. */
    external fun setTheme(handle: Long, palette: IntArray)

    /** What the calls since the last take caused; [GhosttyEvent.decode] reads it. */
    external fun takeEvents(handle: Long): ByteArray?

    external fun alternateScreen(handle: Long): Boolean

    external fun mouseTracking(handle: Long): Boolean

    external fun bracketedPaste(handle: Long): Boolean

    external fun synchronizedOutput(handle: Long): Boolean

    external fun title(handle: Long): ByteArray?

    external fun key(handle: Long, keyCode: Int, metaState: Int): ByteArray?

    external fun transcript(handle: Long, main: Boolean): ByteArray?

    external fun scrollbackRows(handle: Long, main: Boolean): Int

    /** [decodeRows] reads it. */
    external fun rows(handle: Long, main: Boolean): ByteArray?

    /** [decodeLinks] reads it. */
    external fun links(handle: Long, main: Boolean): ByteArray?

    /** Frees the copy a [main] read of the primary screen may have kept. */
    external fun dropCopy(handle: Long)
}

/** What a native call caused, for the main thread to act on. `ghostty_shim.h`'s `PN_EVENT_*` is the other side. */
internal sealed interface GhosttyEvent {
    class Reply(val bytes: ByteArray) : GhosttyEvent

    data object Bell : GhosttyEvent

    data object Title : GhosttyEvent

    class Notify(val title: String?, val body: String) : GhosttyEvent

    class Copy(val text: String) : GhosttyEvent

    data object Colors : GhosttyEvent

    companion object {
        fun decode(bytes: ByteArray?): List<GhosttyEvent> {
            val b = wrap(bytes ?: return emptyList())
            return buildList {
                while (b.hasRemaining()) {
                    val kind = b.get().toInt()
                    val payload = ByteArray(b.getInt()).also { b.get(it) }
                    when (kind) {
                        0 -> add(Reply(payload))
                        1 -> add(Bell)
                        2 -> add(Title)
                        3 -> add(notification(payload))
                        4 -> add(Copy(String(payload)))
                        5 -> add(Colors)
                    }
                }
            }
        }

        private fun notification(payload: ByteArray): Notify {
            val titleLength = wrap(payload).getInt()
            val title = String(payload, Int.SIZE_BYTES, titleLength)
            return Notify(title.ifEmpty { null }, String(payload, Int.SIZE_BYTES + titleLength, payload.size - Int.SIZE_BYTES - titleLength))
        }
    }
}

/** The shim's little-endian view of [bytes]. */
internal fun wrap(bytes: ByteArray): ByteBuffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
