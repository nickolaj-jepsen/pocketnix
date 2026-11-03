plugins {
    id("pocketnix.android.compose")
}

// libghostty-vt from Nix (nix/android.nix): without it the ghostty engine says it isn't available.
val ghosttyVt: String? = providers.environmentVariable("POCKETNIX_GHOSTTY_VT").orNull

android {
    // The ghostty engine's native half, in debug builds only: its knob is debug-only, so a release would carry it unused.
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = libs.versions.cmake.get()
        }
    }
    buildTypes.getByName("debug").externalNativeBuild.cmake.arguments += listOfNotNull(ghosttyVt?.let { "-DPOCKETNIX_GHOSTTY_VT=$it" })
}

// The contract test's host build of the same library (nix/gradle.nix): without it, the ghostty run skips.
providers.environmentVariable("POCKETNIX_GHOSTTY_JNI").orNull?.let { jni ->
    tasks.withType<Test>().configureEach { systemProperty("java.library.path", jni) }
}

dependencies {
    implementation(project(":core"))
    implementation(project(":core-ui"))
    implementation(project(":terminal-view"))

    testImplementation(project(":testing"))
}
