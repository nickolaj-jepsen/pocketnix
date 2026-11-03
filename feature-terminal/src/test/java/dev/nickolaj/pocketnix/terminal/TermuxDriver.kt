package dev.nickolaj.pocketnix.terminal

import dev.nickolaj.pocketnix.terminal.termux.TermuxModel

/** Runs what the main thread's handler would for [Tab.model]; see [TermuxModel.drainOutput]. */
fun Tab.drainOutput() = (model as TermuxModel).drainOutput()
