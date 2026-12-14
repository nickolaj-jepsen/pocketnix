package dev.nickolaj.pocketnix.terminal

import dev.nickolaj.pocketnix.agent.Snippet

/** One command-palette row: a module snippet, or a shell history entry, typed as [command]; or an app [action], which types nothing. */
data class PaletteEntry(val label: String, val command: String, val submit: Boolean, val snippet: Boolean, val action: (() -> Unit)? = null)

/** An app action the palette offers by its [label]. */
class PaletteAction(val label: String, val run: () -> Unit)

object Palette {
    /**
     * The rows for [query]: matching [actions] first, then matching snippets,
     * in the module's order, then matching history (newest first) that no
     * snippet already offers. Every word of the query must appear, in any case
     * and order.
     */
    fun entries(snippets: List<Snippet>, history: List<String>, query: String, actions: List<PaletteAction> = emptyList()): List<PaletteEntry> {
        val words = query.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        fun matches(vararg fields: String) = words.all { w -> fields.any { it.lowercase().contains(w) } }
        val fromActions = actions.filter { matches(it.label) }.map { PaletteEntry(it.label, "", submit = false, snippet = false, action = it.run) }
        val fromSnippets = snippets.filter { matches(it.name, it.command) }
            .map { PaletteEntry(it.name, it.command, it.submit, snippet = true) }
        val offered = snippets.map { it.command }.toSet()
        val fromHistory = history.filter { it !in offered && matches(it) }
            .map { PaletteEntry(it, it, submit = false, snippet = false) }
        return fromActions + fromSnippets + fromHistory
    }
}
