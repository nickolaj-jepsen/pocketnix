// Modified by the pocketnix project, 2026-12-28: context menu, copy, share, paste, a mouse's buttons, dead keys and the input connection go through the client.
package com.termux.view;

import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.inputmethod.InputConnection;

import com.termux.terminal.TerminalSession;

/**
 * The interface for communication between {@link TerminalView} and its client. It allows for getting
 * various  configuration options from the client and for sending back data to the client like logs,
 * key events, both hardware and IME (which makes it different from that available with
 * {@link View#setOnKeyListener(View.OnKeyListener)}, etc. It must be set for the
 * {@link TerminalView} through {@link TerminalView#setTerminalViewClient(TerminalViewClient)}.
 */
public interface TerminalViewClient {

    /**
     * Callback function on scale events according to {@link ScaleGestureDetector#getScaleFactor()}.
     */
    float onScale(float scale);



    /**
     * On a single tap on the terminal if terminal mouse reporting not enabled.
     */
    void onSingleTapUp(MotionEvent e);

    boolean shouldBackButtonBeMappedToEscape();

    boolean shouldEnforceCharBasedInput();

    boolean shouldUseCtrlSpaceWorkaround();

    boolean isTerminalViewSelected();



    void copyModeChanged(boolean copyMode);



    /** The connection for a phone's keyboard, which types through {@link TerminalView#typeText} and {@link TerminalView#onKeyDown}. */
    InputConnection onCreateInputConnection();

    boolean onKeyDown(int keyCode, KeyEvent e, TerminalSession session);

    /**
     * A key that types {@code unicodeChar}, 0 for none and with {@link android.view.KeyCharacterMap#COMBINING_ACCENT} for
     * a dead key, is about to be typed: a waiting accent goes on it, or ahead of it. True if the key is used up by that.
     */
    boolean onAccent(KeyEvent event, int unicodeChar, boolean shortcut);

    boolean onKeyUp(int keyCode, KeyEvent e);

    boolean onLongPress(MotionEvent event);

    /**
     * A touch event ahead of the view's gestures, which don't get it if this is true: a mouse's buttons are the client's
     * to handle, with {@link TerminalView#sendMouseEventCode} for a program that reads them.
     */
    boolean onMouseEvent(MotionEvent event);

    /** The rows down that a mouse's wheel scrolls, turned by {@code turn}, {@link MotionEvent#AXIS_VSCROLL}. */
    int onMouseWheel(float turn);

    /** A context menu is wanted at view-relative pixels: More on a selection. */
    void onContextMenu(float x, float y);

    /** The user copied this selected text. */
    void onCopySelection(String text);

    /** The user shares this selected text. */
    void onShareSelection(String text);

    /** The user asked to paste, on a selection; never from guest output. */
    void onPasteRequested();



    boolean readControlKey();

    boolean readAltKey();

    boolean readShiftKey();

    boolean readFnKey();



    boolean onCodePoint(int codePoint, boolean ctrlDown, TerminalSession session);


    void onEmulatorSet();


    void logError(String tag, String message);

    void logWarn(String tag, String message);

    void logInfo(String tag, String message);

    void logDebug(String tag, String message);

    void logVerbose(String tag, String message);

    void logStackTraceWithMessage(String tag, String message, Exception e);

    void logStackTrace(String tag, Exception e);

}
