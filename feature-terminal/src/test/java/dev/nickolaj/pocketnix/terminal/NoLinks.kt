package dev.nickolaj.pocketnix.terminal

import dev.nickolaj.pocketnix.agent.Forward

/** [TerminalLinks] to nowhere. */
internal object NoLinks : TerminalLinks {
    override fun openUrl(url: String) = Unit
    override fun openDocument(path: String) = Unit
    override fun shareText(text: String, name: String) = Unit
    override fun listening() = emptyList<Forward>()
    override fun offerable() = emptySet<Int>()
    override suspend fun forward(port: Int): Forward = error("no forward")
}
