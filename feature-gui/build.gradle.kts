plugins {
    id("pocketnix.android.compose")
}

android {
    // The GUI renderer's C half.
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = libs.versions.cmake.get()
        }
    }
}

dependencies {
    implementation(project(":core"))
    implementation(project(":core-ui"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)

    testImplementation(project(":testing"))
    // A pure-Java zstd, to mirror a real compositor's commits on the JVM.
    testImplementation("io.airlift:aircompressor:0.27")
}
