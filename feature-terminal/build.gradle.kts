plugins {
    id("pocketnix.android.compose")
}

dependencies {
    implementation(project(":core"))
    implementation(project(":core-ui"))
    implementation(project(":terminal-view"))

    testImplementation(project(":testing"))
}
