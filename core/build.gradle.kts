plugins {
    id("pocketnix.android.library")
}

android {
    // GuestRam's native half.
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = libs.versions.cmake.get()
        }
    }
}

dependencies {
    // Flows and scopes are in the feature API.
    api(libs.kotlinx.coroutines.android)

    testImplementation(project(":testing"))
}
