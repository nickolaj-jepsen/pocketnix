plugins {
    id("pocketnix.android.compose")
}

dependencies {
    api(project(":core"))
    // Composables and Material types are in this module's API.
    api(platform(libs.androidx.compose.bom))
    api(libs.androidx.compose.ui)
    api(libs.androidx.compose.material3)

    testImplementation(project(":testing"))
}
