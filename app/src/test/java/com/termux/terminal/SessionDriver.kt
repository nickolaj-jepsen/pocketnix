package com.termux.terminal

import android.os.Message

/**
 * Hands the emulator the output [TerminalBackend] delivered, as the main
 * thread's handler does: android.jar's stub `Handler` never runs a message.
 * Call on the thread standing in for the main thread.
 */
fun TerminalSession.drainOutput() = mMainThreadHandler.handleMessage(Message())

/** Ends the session as its backend's exit does. */
fun TerminalSession.end() = cleanupResources(0)
