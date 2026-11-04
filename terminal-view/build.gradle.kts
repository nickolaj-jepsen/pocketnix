plugins {
    id("pocketnix.android.library")
}

android {
    // Upstream's: the module's R and BuildConfig only.
    namespace = "com.termux.view"
}

dependencies {
    api(project(":terminal-emulator"))
    implementation(libs.androidx.annotation)

    testImplementation(libs.junit)
}
