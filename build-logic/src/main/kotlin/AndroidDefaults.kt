import com.android.build.api.dsl.CommonExtension
import com.android.build.api.dsl.CompileOptions
import org.gradle.api.JavaVersion
import org.gradle.api.Project
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.TestDescriptor
import org.gradle.api.tasks.testing.TestListener
import org.gradle.api.tasks.testing.TestOutputEvent
import org.gradle.api.tasks.testing.TestOutputListener
import org.gradle.api.tasks.testing.TestResult
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.api.tasks.testing.logging.TestLogEvent
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.withType

/** What the app and every library module share: SDK levels, ABIs, unit test and lint setup. */
internal fun Project.configureAndroidDefaults() {
    extensions.configure<CommonExtension> {
        compileSdk {
            version = release(36) {
                minorApiLevel = 1
            }
        }
        // android.system.virtualmachine arrived in API 34.
        defaultConfig.minSdk = 34
        defaultConfig.ndk.abiFilters += "arm64-v8a"
        // The x86_64 emulator runs native code untranslated, so its timings and crashes are real.
        buildTypes.getByName("debug").ndk.abiFilters += "x86_64"
        // KeyEvent constants compile inline; android.jar's stubs (Log) return defaults instead of throwing.
        testOptions.unitTests.isReturnDefaultValues = true
        // Errors and warnings fail the build; version-bump checks are too noisy for CI.
        lint.warningsAsErrors = true
        lint.disable += setOf("GradleDependency", "AndroidGradlePluginVersion", "NewerVersionAvailable")
    }
    tasks.withType<Test>().configureEach {
        // The integration tests' opt-ins (nix run .#gradle sets them): inputs, so setting one reruns the tests. What a
        // test takes from the environment or another module and isn't declared here or there, the build cache replays over.
        for (name in listOf("POCKETNIX_AGENT", "POCKETNIX_COMPOSITOR", "POCKETNIX_FOOT", "POCKETNIX_GUI_CLIENT", "POCKETNIX_SSHD", "FONTCONFIG_FILE")) {
            inputs.property(name, providers.environmentVariable(name).orElse(""))
        }
        // CI's log is all there is of a failure there: its exception in full, and what the test printed.
        testLogging {
            events(TestLogEvent.FAILED)
            exceptionFormat = TestExceptionFormat.FULL
        }
        val output = FailedTestOutput()
        addTestOutputListener(output)
        addTestListener(output)
    }
}

/** Holds each test's stdout and stderr, and logs them only if it fails, so that passing tests stay quiet. */
private class FailedTestOutput :
    TestListener,
    TestOutputListener {
    private val held = mutableMapOf<String, StringBuilder>()

    private val TestDescriptor.key get() = "$className#$name"

    override fun onOutput(testDescriptor: TestDescriptor, outputEvent: TestOutputEvent) {
        synchronized(held) { held.getOrPut(testDescriptor.key) { StringBuilder() }.append(outputEvent.message) }
    }

    override fun afterTest(testDescriptor: TestDescriptor, result: TestResult) = release(testDescriptor, result)

    override fun afterSuite(suite: TestDescriptor, result: TestResult) = release(suite, result)

    override fun beforeTest(testDescriptor: TestDescriptor) {}

    override fun beforeSuite(suite: TestDescriptor) {}

    private fun release(test: TestDescriptor, result: TestResult) {
        val out = synchronized(held) { held.remove(test.key) } ?: return
        if (result.resultType == TestResult.ResultType.FAILURE && out.isNotBlank()) {
            // println: a Gradle logger's lines from a test listener never reach the console.
            println("${test.key} output:\n${out.toString().trimEnd().prependIndent("    ")}")
        }
    }
}

/** [CommonExtension] doesn't carry `compileOptions`, so each plugin calls this on its own extension's. */
internal fun CompileOptions.useJava17() {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
