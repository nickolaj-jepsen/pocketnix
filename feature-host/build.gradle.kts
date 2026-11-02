plugins {
    id("pocketnix.android.library")
}

dependencies {
    implementation(project(":core"))

    testImplementation(project(":testing"))
}
