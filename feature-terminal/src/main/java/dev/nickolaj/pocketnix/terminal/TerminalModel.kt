package dev.nickolaj.pocketnix.terminal

/**
 * One tab's emulator over a [TerminalBackend]. Every call, and every [Listener]
 * call, is on the main thread, except that [running] may be read from any.
 *
 * Until the first [resize] nothing runs: reads answer as for an empty terminal,
 * and [paste] and [key] take nothing.
 *
 * Guest output is untrusted: an emulator bug must cost garbled text, not a throw
 * on the main thread, which would power off the VM.
 */
interface TerminalModel {
    /** Which screen a read is of. */
    enum class Screen {
        /** What shows: the alternate screen while a full-screen program runs. */
        ACTIVE,

        /** The shell's screen and scrollback, whatever shows. */
        MAIN
    }

    /** Told what the terminal's output and session do. */
    var listener: Listener?

    /** What it has cost; the surface showing it adds its draws. */
    val counters: TerminalCounters

    /** Whether the session is on; false from its end ([Listener.finished]). */
    val running: Boolean

    /** The title the program set, or null. */
    val title: String?

    /** Whether the program asked for mouse events, so a tap is its click. */
    val mouseTracking: Boolean

    /** Whether the alternate screen shows; if not, both [Screen]s read the same. */
    val alternateScreen: Boolean

    /** The terminal's size; the first call starts the backend at it, and later ones also tell the backend. */
    fun resize(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int)

    /** Sends [text] to the session as is; an ended session drops it. */
    fun write(text: String)

    /**
     * Sends [text] as a paste, safe from ending or faking its bracket, bracketed
     * when the program asked, and [submit] presses Enter after it. False when no
     * running session took it; nothing to send counts as taken.
     */
    fun paste(text: String, submit: Boolean): Boolean

    /**
     * Sends Android key [keyCode], with `KeyEvent.META_*` [metaState], as the
     * program's modes encode it. False when it encodes to nothing.
     */
    fun key(keyCode: Int, metaState: Int = 0): Boolean

    /** The [screen]'s scrollback and rows as text, wrapped lines joined. Whitespace is trimmed from both ends, so the first line's indent goes. */
    fun transcript(screen: Screen): String

    /** How many rows of scrollback the [screen] has. */
    fun scrollbackRows(screen: Screen): Int

    /** The [screen]'s rows, from the oldest of [scrollbackRows] on. */
    fun rows(screen: Screen): List<BufferRow>

    /** The OSC 8 links on the [screen], at rows counted from its first on screen, scrollback's being negative. */
    fun hyperlinks(screen: Screen): List<LinkAt>

    /** Makes [palette] the defaults, dropping colours the program set; a later [reset] returns to it. */
    fun setTheme(palette: TerminalPalette)

    /** Resets modes and colours, as a program's reset does. */
    fun reset()

    /**
     * Continues an ended session on [backend], which starts at the terminal's size: the screen and scrollback stay and the
     * backend's output follows. False, doing nothing, for a model that hasn't started or still runs.
     */
    fun resume(backend: TerminalBackend): Boolean

    /** Ends the session as a hang-up, through the backend, which still reports its end. */
    fun finish()

    /** Ends the session as a lost link ([TerminalBackend.disconnect]), which it still reports. */
    fun disconnect()

    /** On the main thread, as [TerminalModel] is. */
    interface Listener {
        /** New output to draw. */
        fun screenChanged()

        fun titleChanged()

        /** The session ended; its reason or status is in the transcript. */
        fun finished()

        fun bell()

        /** An OSC 9 ([title] null) or OSC 777 notification. */
        fun notify(title: String?, body: String)

        /**
         * The program put [text] on the clipboard, such as by OSC 52: the program's
         * own copy, never the user's, which is [TerminalSurface.Client.copy]. A query
         * (`?`) is no copy, and a program can't read the clipboard, so nothing here
         * asks for its text.
         */
        fun copy(text: String)

        /** The program changed the colours in use. */
        fun colorsChanged()
    }
}
