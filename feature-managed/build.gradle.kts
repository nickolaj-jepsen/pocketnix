plugins {
    id("pocketnix.android.compose")
}

dependencies {
    implementation(project(":core"))
    implementation(project(":core-ui"))
    implementation(libs.androidx.core.ktx)

    testImplementation(project(":testing"))
}
