// Modified by the pocketnix project, 2026-12-18: what the emulator asks and logs only, without a session's callbacks; a version string.
package com.termux.terminal;

import androidx.annotation.Nullable;

/** What a {@link TerminalEmulator} asks of the app around it, and where it and the view log. */
public interface TerminalSessionClient {

    void onTerminalCursorStateChange(boolean state);

    Integer getTerminalCursorStyle();

    /** The name and version XTVERSION reports. Null or empty reports {@link TerminalEmulator#DEFAULT_VERSION_STRING}. */
    @Nullable
    default String getTerminalVersionString() {
        return null;
    }

    void logError(String tag, String message);

    void logWarn(String tag, String message);

    void logInfo(String tag, String message);

    void logDebug(String tag, String message);

    void logVerbose(String tag, String message);

    void logStackTraceWithMessage(String tag, String message, Exception e);

    void logStackTrace(String tag, Exception e);

}
