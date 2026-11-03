import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.variant.ApplicationAndroidComponentsExtension
import com.android.build.api.variant.BuiltArtifactsLoader
import java.io.File
import java.util.zip.ZipFile
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.register

/** The app's assets under this directory: `index.tsv`, and the texts its rows name by relative path. */
private const val ASSETS_DIR = "licences"

/**
 * The APK's third-party notices: every variant's assets get `licences/`, rendered from
 * `third-party/` and the native notices from Nix (`POCKETNIX_QEMU_NOTICES`), and assembling the
 * release fails unless they cover its dependency graph and what the APK really holds. A debug build
 * shows the release's notices, and outside Nix goes without the native part.
 */
class ThirdPartyNoticesPlugin : Plugin<Project> {
    override fun apply(target: Project) = with(target) {
        val root = rootProject.layout.projectDirectory
        val mavenTable = root.file("third-party/maven.tsv")
        val projectTable = root.file("third-party/project.tsv")
        val native = providers.environmentVariable("POCKETNIX_QEMU_NOTICES")

        // Read now, as Gradle needs the texts named as inputs: the configuration cache tracks both files.
        val committed = (Rule.parse(mavenTable.asFile).flatMap { it.texts } + NoticeRow.parse(projectTable.asFile).flatMap { it.texts })
            .distinct().map { root.file(it).asFile }

        extensions.configure<ApplicationAndroidComponentsExtension> {
            onVariants { variant ->
                val cap = variant.name.replaceFirstChar { it.uppercase() }
                val generate = tasks.register<GenerateThirdPartyNotices>("generate${cap}ThirdPartyNotices") {
                    modules.set(releaseModules())
                    maven.set(mavenTable)
                    projectRows.set(projectTable)
                    texts.from(committed)
                    repoRoot.set(root.asFile.absolutePath)
                    nativeNotices.set(layout.dir(native.map { File(it) }))
                    nativeRequired.set(variant.name == "release")
                    output.set(layout.buildDirectory.dir("generated/thirdPartyNotices/${variant.name}"))
                }
                variant.sources.assets?.addGeneratedSourceDirectory(generate, GenerateThirdPartyNotices::output)

                if (variant.name == "release") {
                    val check = tasks.register<CheckThirdPartyNotices>("checkReleaseThirdPartyNotices") {
                        modules.set(releaseModules())
                        maven.set(mavenTable)
                        apkDir.set(variant.artifacts.get(SingleArtifact.APK))
                        loader.set(variant.artifacts.getBuiltArtifactsLoader())
                        stamp.set(layout.buildDirectory.file("thirdPartyNotices/checked"))
                    }
                    tasks.matching { it.name == "assembleRelease" }.configureEach { dependsOn(check) }
                }
            }
        }
    }

    private fun Project.releaseModules() = configurations.getByName("releaseRuntimeClasspath").incoming.resolutionResult.rootComponent.map(::moduleIds)
}

/** `group:name:version` of every external module under [root]. */
private fun moduleIds(root: ResolvedComponentResult): List<String> {
    val seen = mutableSetOf<ResolvedComponentResult>()
    fun walk(component: ResolvedComponentResult) {
        if (seen.add(component)) {
            component.dependencies.filterIsInstance<ResolvedDependencyResult>().forEach { walk(it.selected) }
        }
    }
    walk(root)
    return seen.map { it.id }.filterIsInstance<ModuleComponentIdentifier>()
        .map { "${it.group}:${it.module}:${it.version}" }.distinct().sorted()
}

/** One row of the shipped `index.tsv`, and of `third-party/project.tsv` and Nix's `native.tsv`. */
private data class NoticeRow(
    val name: String,
    val version: String,
    val licence: String,
    val upstream: String,
    val carried: String,
    val files: List<String>,
    val texts: List<String>
) {
    fun render() = listOf(name, version, licence, upstream, carried, files.joinToString(","), texts.joinToString(",")).joinToString("\t")

    companion object {
        fun parse(file: File) = parse(file.readLines())

        fun parse(lines: List<String>) = dataLines(lines).map { line ->
            val f = line.split('\t')
            require(f.size == 7) { "a notice row has 7 fields: $line" }
            NoticeRow(f[0], f[1], f[2], f[3], f[4], commaList(f[5]), commaList(f[6]))
        }
    }
}

/** A `third-party/maven.tsv` row: a `group:name:version` glob, and what it says of the modules it matches. */
private data class Rule(
    val pattern: String,
    val name: String,
    val licence: String,
    val upstream: String,
    val files: List<String>,
    val texts: List<String>
) {
    private val regex = Regex(pattern.split('*').joinToString(".*") { Regex.escape(it) })

    fun matches(module: String) = regex.matches(module)

    companion object {
        fun parse(file: File) = dataLines(file.readLines()).map { line ->
            val f = line.split('\t')
            require(f.size == 6) { "a maven.tsv row has 6 fields: $line" }
            Rule(f[0], f[1], f[2], f[3], commaList(f[4]), commaList(f[5]))
        }
    }
}

private fun dataLines(lines: List<String>) = lines.filter { it.isNotBlank() && !it.startsWith("#") }

private fun commaList(field: String) = field.split(',').filter { it.isNotEmpty() }

/** Renders [output]`/licences`. Modules no rule matches are left out here: [CheckThirdPartyNotices] fails on them. */
@CacheableTask
abstract class GenerateThirdPartyNotices : DefaultTask() {
    @get:Input abstract val modules: ListProperty<String>

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val maven: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val projectRows: RegularFileProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val texts: ConfigurableFileCollection

    @get:Input abstract val repoRoot: Property<String>

    @get:InputDirectory @get:Optional
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val nativeNotices: DirectoryProperty

    @get:Input abstract val nativeRequired: Property<Boolean>

    @get:OutputDirectory abstract val output: DirectoryProperty

    @TaskAction
    fun render() {
        val dir = output.dir(ASSETS_DIR).get().asFile
        dir.deleteRecursively()
        dir.mkdirs()
        val repo = File(repoRoot.get())

        // Repo paths flatten into one directory, each text once, however many rows name it.
        fun committedText(path: String): String {
            val name = "texts/" + path.replace('/', '_')
            repo.resolve(path).copyTo(dir.resolve(name), overwrite = true)
            return name
        }
        val rows = NoticeRow.parse(projectRows.get().asFile).map { it.copy(texts = it.texts.map(::committedText)) } +
            mavenRows { path -> committedText(path) } +
            nativeRows(dir)
        // What the APK runs or loads comes first, so that QEMU isn't lost among the crates.
        val shown = rows.sortedWith(compareBy({ it.files.isEmpty() }, { it.name.lowercase() }))
        dir.resolve("index.tsv").writeText(shown.joinToString("") { it.render() + "\n" })
    }

    private fun mavenRows(text: (String) -> String) = Rule.parse(maven.get().asFile).mapNotNull { rule ->
        val matched = modules.get().filter(rule::matches)
        if (matched.isEmpty()) return@mapNotNull null
        val versions = matched.map { it.substringAfterLast(':') }.distinct()
        NoticeRow(
            name = rule.name,
            version = versions.singleOrNull() ?: "",
            licence = rule.licence,
            upstream = rule.upstream,
            carried = matched.joinToString(", "),
            files = rule.files,
            texts = rule.texts.map(text)
        )
    }

    private fun nativeRows(dir: File): List<NoticeRow> {
        if (!nativeNotices.isPresent || !nativeNotices.get().asFile.isDirectory) {
            if (nativeRequired.get()) throw GradleException("POCKETNIX_QEMU_NOTICES is no directory: build through nix run .#gradle")
            return emptyList()
        }
        val native = nativeNotices.get().asFile
        native.resolve("texts").copyRecursively(dir.resolve("native"), overwrite = true)
        dir.resolve("native").walkTopDown().forEach { it.setWritable(true) }
        return NoticeRow.parse(native.resolve("native.tsv")).map { row ->
            row.copy(texts = row.texts.map { "native/" + it.removePrefix("texts/") })
        }
    }
}

/**
 * Fails unless the notices cover the release: every module of its graph has a `third-party/maven.tsv`
 * rule and every rule has a module, the APK's native libraries and assets are exactly those its
 * `index.tsv` names, and every text a row names is in the APK.
 */
abstract class CheckThirdPartyNotices : DefaultTask() {
    @get:Input abstract val modules: ListProperty<String>

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val maven: RegularFileProperty

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val apkDir: DirectoryProperty

    @get:Internal abstract val loader: Property<BuiltArtifactsLoader>

    @get:OutputFile abstract val stamp: RegularFileProperty

    @TaskAction
    fun check() {
        val problems = mutableListOf<String>()
        val rules = Rule.parse(maven.get().asFile)
        modules.get().filter { m -> rules.none { it.matches(m) } }.forEach {
            problems += "no third-party/maven.tsv rule covers $it: read its licence, then add one"
        }
        rules.filter { r -> modules.get().none(r::matches) }.forEach {
            problems += "third-party/maven.tsv's ${it.pattern} matches nothing in the release's dependencies"
        }

        val apk = loader.get().load(apkDir.get())?.elements?.singleOrNull()?.outputFile
            ?: throw GradleException("no single release APK in ${apkDir.get()}")
        ZipFile(apk).use { zip ->
            val entries = zip.entries().asSequence().map { it.name }.toSet()
            val index = zip.getEntry("assets/$ASSETS_DIR/index.tsv")
                ?: throw GradleException("the release APK has no assets/$ASSETS_DIR/index.tsv")
            val rows = NoticeRow.parse(zip.getInputStream(index).bufferedReader().readLines())
            val named = rows.flatMap { it.files }.toSet()
            val carried = entries.mapNotNull(::noticedFile).toSet()
            (carried - named).forEach { problems += "the release APK carries $it, and no notice names it" }
            (named - carried).forEach { problems += "a notice names $it, and the release APK doesn't carry it" }
            rows.forEach { row ->
                row.texts.filter { "assets/$ASSETS_DIR/$it" !in entries }.forEach {
                    problems += "${row.name}'s text $it isn't in the release APK"
                }
                if (row.texts.isEmpty()) problems += "${row.name} has no licence text"
            }
        }
        if (problems.isNotEmpty()) {
            throw GradleException("the release's third-party notices are stale:\n" + problems.joinToString("\n") { "  $it" })
        }
        stamp.get().asFile.writeText("checked\n")
    }

    /** How the notices name [entry]: a native library by file name, an asset by path; null for what needs no notice of its own. */
    private fun noticedFile(entry: String): String? = when {
        entry.startsWith("lib/") && entry.endsWith(".so") -> entry.substringAfterLast('/')
        entry.startsWith("assets/$ASSETS_DIR/") || entry.startsWith("assets/dexopt/") -> null
        entry.startsWith("assets/") && !entry.endsWith("/") -> entry
        else -> null
    }
}
