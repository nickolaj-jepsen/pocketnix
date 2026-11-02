package com.termux.terminal

import android.os.Message

/**
 * Hands the emulator the output [TerminalBackend] delivered, as the main
 * thread's handler does: android.jar's stub `Handler` never runs a message.
 * A copy of `:feature-terminal`'s, as test sources don't cross modules.
 */
fun TerminalSession.drainOutput() = mMainThreadHandler.handleMessage(Message())
