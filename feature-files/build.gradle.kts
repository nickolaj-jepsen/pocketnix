plugins {
    id("pocketnix.android.library")
}

dependencies {
    implementation(project(":core"))
    implementation(libs.androidx.core.ktx)

    testImplementation(project(":testing"))
}
