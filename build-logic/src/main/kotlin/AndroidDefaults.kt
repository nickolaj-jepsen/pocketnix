import com.android.build.api.dsl.CommonExtension
import com.android.build.api.dsl.CompileOptions
import org.gradle.api.JavaVersion
import org.gradle.api.Project
import org.gradle.api.tasks.testing.Test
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
        // Errors fail the build. A baseline, where a module has one, holds warnings from before lint ran in CI;
        // it quotes source by line, so a new module goes without.
        file("lint-baseline.xml").takeIf { it.isFile }?.let { lint.baseline = it }
    }
    tasks.withType<Test>().configureEach {
        // The integration tests' opt-ins (nix run .#gradle sets them): inputs, so setting one reruns the tests.
        for (name in listOf("POCKETNIX_AGENT", "POCKETNIX_COMPOSITOR", "POCKETNIX_GUI_CLIENT", "POCKETNIX_SSHD")) {
            inputs.property(name, providers.environmentVariable(name).orElse(""))
        }
    }
}

/** [CommonExtension] doesn't carry `compileOptions`, so each plugin calls this on its own extension's. */
internal fun CompileOptions.useJava17() {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
