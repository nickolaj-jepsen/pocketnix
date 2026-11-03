plugins {
    id("pocketnix.android.library")
}

dependencies {
    implementation(project(":core"))
    implementation(project(":engine-disk"))

    testImplementation(project(":testing"))
}
