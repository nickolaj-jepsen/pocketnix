plugins {
    id("pocketnix.android.library")
}

android {
    // Upstream's: the module's R and BuildConfig only.
    namespace = "com.termux.emulator"
    // Vendored upstream Termux: keep lint on errors only rather than churning upstream files.
    lint.warningsAsErrors = false
}

dependencies {
    implementation(libs.androidx.annotation)

    testImplementation(libs.junit)
}
