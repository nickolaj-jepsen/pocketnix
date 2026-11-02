plugins {
    id("pocketnix.android.library")
}

dependencies {
    api(project(":core"))
    // RealAgent skips a test through it.
    api(libs.junit)
    // The platform's org.json is a stub on the JVM; tests need a real one.
    api(libs.json)
}
