package dev.nickolaj.pocketnix

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * No import cycle between the top-level packages of all the Gradle modules
 * (the files directly in `dev.nickolaj.pocketnix` are the package `root`), so
 * each can become a module of its own (docs/architecture.md), but through the
 * edges in [TOLERATED] until the item named there removes them. Gradle only
 * sees the cycles between modules; this also sees those inside `:app`.
 */
class PackageCycleTest {
    @Test
    fun topLevelPackagesFormNoCycle() {
        // Gradle runs a module's tests in its directory.
        val repo = File("..")
        val sources = sources(repo)
        assertTrue("no sources under ${repo.absolutePath}", sources.isNotEmpty())
        val edges = edges(sources)
        val gone = TOLERATED.keys.filter { (from, to) -> edges[from]?.containsKey(to) != true }
        assertTrue("tolerated edges that are gone, to drop from TOLERATED: $gone", gone.isEmpty())
        val cycles = cycles(edges.mapValues { (from, out) -> out.filterKeys { to -> (from to to) !in TOLERATED } })
        assertTrue("package cycles:\n" + cycles.joinToString("\n\n"), cycles.isEmpty())
    }

    @Test
    fun aCycleThroughTheRootPackageIsFound() {
        val cycle = cycles(
            edges(
                mapOf(
                    "Vm.kt" to "package dev.nickolaj.pocketnix\n\nimport dev.nickolaj.pocketnix.gui.GuiSession\n",
                    "gui/GuiSession.kt" to "package dev.nickolaj.pocketnix.gui\n\nimport dev.nickolaj.pocketnix.R\n",
                    "engine/VmEngine.kt" to "package dev.nickolaj.pocketnix.engine\n\n/** [dev.nickolaj.pocketnix.core.GuestRam] */\nconst val A = \"dev.nickolaj.pocketnix.gui.START\"\n"
                )
            )
        ).single()
        assertTrue(cycle, cycle.contains("gui <-> root:"))
    }

    @Test
    fun aCycleAcrossModulesIsFound() {
        val repo = Files.createTempDirectory("package-cycle").toFile()
        try {
            fun module(name: String, file: String, text: String) {
                val root = File(repo, name).apply { mkdirs() }
                File(root, "build.gradle.kts").writeText("")
                File(root, "src/main/java/dev/nickolaj/pocketnix/$file").apply { parentFile?.mkdirs() }.writeText(text)
            }
            module("core", "core/Feature.kt", "package dev.nickolaj.pocketnix.core\n\nimport dev.nickolaj.pocketnix.gui.GuiSession\n")
            module("app", "gui/GuiSession.kt", "package dev.nickolaj.pocketnix.gui\n\nimport dev.nickolaj.pocketnix.core.Feature\n")
            val cycle = cycles(edges(sources(repo))).single()
            assertTrue(cycle, cycle.contains("core <-> gui:"))
        } finally {
            repo.deleteRecursively()
        }
    }

    private companion object {
        const val PKG = "dev.nickolaj.pocketnix"

        // agent and core land in one Gradle module, :core, so imports between them are no cycle.
        val UNITS = mapOf("agent" to "core")

        // Known edges that close cycles, with what makes them; each goes when that code moves.
        val TOLERATED = mapOf(
            "gui" to "managed" to "the launcher's package search, SERVICES",
            "terminal" to "root" to "MainActivity, R",
            "gui" to "root" to "MainActivity, R, and StopActivity's PocketnixApp and Vm: it stays in :app",
            "ui" to "root" to "Vm, Settings, KnobRegistry: screens that stay in :app",
            "provision" to "root" to "PocketnixApp: ProvisionProvider stays in :app",
            "service" to "root" to "PocketnixApp, Vm, MainActivity, R: VmService, VmTileService and BootReceiver stay in :app"
        )

        // What's under PKG that's no package: a feature module's namespace, for its R.
        const val MODULE_NAMESPACES = "feature"

        val PACKAGE = Regex("""^package\s+([\w.]+)""", RegexOption.MULTILINE)
        val STRING = Regex(""""(?:\\.|[^"\\])*"""")
        val REFERENCE = Regex("""\b${Regex.escape(PKG)}\.([A-Za-z_]\w*)""")

        /**
         * The Kotlin sources of every Gradle module directly under [repo], by
         * `<module>/<path from its package root>`; a package split across modules
         * counts as one.
         */
        fun sources(repo: File): Map<String, String> {
            val modules = repo.listFiles().orEmpty().filter { File(it, "build.gradle.kts").isFile }
            return modules.flatMap { module ->
                val root = File(module, "src/main/java/dev/nickolaj/pocketnix")
                root.walk().filter { it.extension == "kt" }.map { "${module.name}/${it.relativeTo(root).path}" to it.readText() }.toList()
            }.toMap()
        }

        fun unitOf(pkg: String, packages: Set<String>): String = if (pkg in packages) UNITS[pkg] ?: pkg else "root"

        /**
         * The dependencies between [sources]' top-level packages: for each
         * package, the packages it uses and the files and names that make each
         * edge. A file's dependencies are its imports and the fully qualified
         * names in its code, outside comments and strings.
         */
        fun edges(sources: Map<String, String>): Map<String, Map<String, List<String>>> {
            val packageOf = sources.mapValues { (path, text) ->
                val pkg = PACKAGE.find(text)?.groupValues?.get(1) ?: error("$path has no package line")
                pkg.removePrefix(PKG).removePrefix(".").substringBefore('.').ifEmpty { "root" }
            }
            val packages = packageOf.values.toSet() - "root"
            val edges = sortedMapOf<String, java.util.SortedMap<String, MutableList<String>>>()
            for ((path, text) in sources) {
                val from = unitOf(packageOf.getValue(path), packages)
                for (line in text.lineSequence()) {
                    val code = line.trim().replace(STRING, "\"\"").substringBefore("//")
                    if (code.startsWith("*") || code.startsWith("/*") || code.startsWith("package ")) continue
                    for (m in REFERENCE.findAll(code)) {
                        if (m.groupValues[1] == MODULE_NAMESPACES) continue
                        val to = unitOf(m.groupValues[1], packages)
                        if (to == from) continue
                        val name = code.substring(m.range.first + PKG.length + 1).takeWhile { it.isLetterOrDigit() || it == '_' || it == '.' }
                        edges.getOrPut(from) { sortedMapOf() }.getOrPut(to) { mutableListOf() } += "$path: $name"
                    }
                }
            }
            return edges
        }

        /**
         * The cycles in [edges]: one entry per strongly connected set of
         * packages, naming its edges (two-way ones first) and examples of
         * what makes each.
         */
        fun cycles(edges: Map<String, Map<String, List<String>>>): List<String> {
            fun because(from: String, to: String) = edges.getValue(from).getValue(to).let { why -> why.take(3).joinToString(", ") + if (why.size > 3) ", …" else "" }
            return components(edges.mapValues { it.value.keys }).filter { it.size > 1 }.map { members ->
                val inside = members.flatMap { from -> edges[from].orEmpty().keys.filter { it in members }.map { from to it } }.toSet()
                val (mutual, oneWay) = inside.partition { (from, to) -> (to to from) in inside }
                val lines = mutual.filter { (from, to) -> from < to }.map { (a, b) -> "$a <-> $b: $a -> $b by ${because(a, b)}; $b -> $a by ${because(b, a)}" } +
                    oneWay.map { (from, to) -> "$from -> $to by ${because(from, to)}" }
                "cycle through ${members.joinToString(", ")}:\n" + lines.joinToString("\n") { "  $it" }
            }
        }

        /** Tarjan's strongly connected components of [graph], each sorted. */
        fun components(graph: Map<String, Set<String>>): List<List<String>> {
            val index = mutableMapOf<String, Int>()
            val low = mutableMapOf<String, Int>()
            val stack = ArrayDeque<String>()
            val out = mutableListOf<List<String>>()
            fun visit(v: String) {
                index[v] = index.size
                low[v] = index.getValue(v)
                stack.addLast(v)
                for (w in graph[v].orEmpty()) {
                    if (w !in index) {
                        visit(w)
                        low[v] = minOf(low.getValue(v), low.getValue(w))
                    } else if (w in stack) {
                        low[v] = minOf(low.getValue(v), index.getValue(w))
                    }
                }
                if (low[v] == index[v]) {
                    val c = mutableListOf<String>()
                    do c += stack.removeLast() while (c.last() != v)
                    out += c.sorted()
                }
            }
            for (v in (graph.keys + graph.values.flatten()).sorted()) if (v !in index) visit(v)
            return out
        }
    }
}
