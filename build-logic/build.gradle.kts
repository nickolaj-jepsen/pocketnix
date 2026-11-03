plugins {
    `kotlin-dsl`
}

dependencies {
    // compileOnly: the root build's plugins block puts AGP and the compose plugin on the classpath at their catalog versions.
    compileOnly(libs.android.gradlePlugin)
    compileOnly(libs.compose.gradlePlugin)
}

gradlePlugin {
    plugins {
        register("androidApplication") {
            id = "pocketnix.android.application"
            implementationClass = "AndroidApplicationConventionPlugin"
        }
        register("androidLibrary") {
            id = "pocketnix.android.library"
            implementationClass = "AndroidLibraryConventionPlugin"
        }
        register("thirdPartyNotices") {
            id = "pocketnix.third-party-notices"
            implementationClass = "ThirdPartyNoticesPlugin"
        }
        register("androidCompose") {
            id = "pocketnix.android.compose"
            implementationClass = "AndroidComposeConventionPlugin"
        }
    }
}
