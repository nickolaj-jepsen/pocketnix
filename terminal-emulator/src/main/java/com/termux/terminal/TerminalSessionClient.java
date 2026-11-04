// Modified by the pocketnix project, 2026-11-04: no shell pid; notifications and a version string; OSC 52 pastes are optional; what taking output in cost.
package com.termux.terminal;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * The interface for communication between {@link TerminalSession} and its client. It is used to
 * send callbacks to the client when {@link TerminalSession} changes or for sending other
 * back data to the client like logs.
 */
public interface TerminalSessionClient {

    void onTextChanged(@NonNull TerminalSession changedSession);

    void onTitleChanged(@NonNull TerminalSession changedSession);

    void onSessionFinished(@NonNull TerminalSession finishedSession);

    void onCopyTextToClipboard(@NonNull TerminalSession session, String text);

    default void onPasteTextFromClipboard(@Nullable TerminalSession session) {}

    void onBell(@NonNull TerminalSession session);

    void onColorsChanged(@NonNull TerminalSession session);

    void onTerminalCursorStateChange(boolean state);

    /** A program asked for a notification (OSC 9, OSC 777): {@code title} may be null. */
    default void onNotify(@NonNull TerminalSession session, @Nullable String title, @NonNull String body) {}

    /** The emulator took in {@code bytes} of the backend's output between two {@link System#nanoTime()} readings. */
    default void onOutputTaken(int bytes, long startNanos, long endNanos) {}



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
